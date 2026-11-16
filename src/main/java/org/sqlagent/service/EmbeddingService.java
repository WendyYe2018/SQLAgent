package org.sqlagent.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.sqlagent.config.DatabaseContextHolder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@Slf4j
public class EmbeddingService {

    @Value("${app.database-name:Taobao}")
    private String databaseName;

    private String collectionName;
    private String databaseDisplayName;

    public void setDatabaseName(String database) {
        if (database != null && !database.isBlank()) {
            this.databaseName = database;
            this.databaseDisplayName = database;
            this.collectionName = databaseContextHolder.getCollectionName(database);
            log.info("已切换 EmbeddingService database={} collection={}", database, collectionName);
        }
    }

    @Value("${ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${ollama.embedding-model:nomic-embed-text}")
    private String embeddingModel;

    @Value("${qdrant.base-url:http://localhost:6333}")
    private String qdrantBaseUrl;

    private final SchemaService schemaService;
    private final DatabaseContextHolder databaseContextHolder;
    private final RestTemplate restTemplate;
    private final Set<String> initializedCollections = ConcurrentHashMap.newKeySet();

    public EmbeddingService(SchemaService schemaService, DatabaseContextHolder databaseContextHolder) {
        this.schemaService = schemaService;
        this.databaseContextHolder = databaseContextHolder;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(500000);
        factory.setReadTimeout(1500000);
        this.restTemplate = new RestTemplate(factory);
    }

    @PostConstruct
    public void initializeSchemaCollection() {
        refreshActiveDatabaseContext();
        log.info("初始化 schema collection，database={}, collection={}", databaseDisplayName, collectionName);
        try {
            seedTableMetadata();
        } catch (Exception e) {
            log.warn("初始化 {} 数据库 schema 向量失败，应用仍可正常运行，稍后可手动重试。", databaseDisplayName, e);
        }
    }

    /**
     * 查询路径：
     * 1) 问题 -> embedding；
     * 2) 去 Qdrant 做一次向量召回；
     * 3) 拼装命中的表结构文本；
     * 4) 任何异常都回退到全量 schema。
     */
    public String findRelevantSchema(String question) {
        refreshActiveDatabaseContext();
        if (question == null || question.isBlank()) {
            return schemaService.getSchema();
        }

        List<Double> vector = embed(question);
        if (vector == null || vector.isEmpty()) {
            return schemaService.getSchema();
        }

        try {
            return searchInQdrant(vector);
        } catch (HttpClientErrorException.NotFound e) {
            log.warn("Qdrant collection {} 不存在，自动初始化后重试。question={}", collectionName, question);
            try {
                initializedCollections.remove(collectionName);
                seedTableMetadata();
                return searchInQdrant(vector);
            } catch (Exception retryException) {
                log.warn("重试初始化 schema collection 失败，回退到全量 schema。question={}", question, retryException);
                return schemaService.getSchema();
            }
        } catch (Exception e) {
            log.warn("从 Qdrant 检索相关 schema 失败，回退到全量 schema。question={}", question, e);
            return schemaService.getSchema();
        }
    }

    /**
     * 初始化路径（每个库只做一次）：
     * 1) 扫表 -> 组装文档 -> 生成 embedding；
     * 2) 删除并重建 collection；
     * 3) 批量写入向量点；
     * 4) 标记该库已初始化，后续请求直接复用。
     */
    public synchronized void seedTableMetadata() {
        refreshActiveDatabaseContext();
        // 同一个库只初始化一次，避免每次请求都删建 collection。
        if (initializedCollections.contains(collectionName)) {
            log.debug("Qdrant collection {} 已初始化，复用现有向量索引。", collectionName);
            return;
        }

        log.info("首次为 database={} 初始化 vector collection={} 的 schema 索引", databaseDisplayName, collectionName);

        List<String> tables = getTableNames();
        if (tables.isEmpty()) {
            log.info("未发现数据库表，跳过 schema 向量写入。");
            return;
        }

        List<Map<String, Object>> points = new ArrayList<>();
        for (String tableName : tables) {
            try {
                String document = buildTableDocument(tableName);
                if (document == null || document.isBlank()) {
                    continue;
                }
                List<Double> vector = embed(document);
                if (vector == null || vector.isEmpty()) {
                    log.warn("表 {} embedding 失败，跳过写入。", tableName);
                    continue;
                }

                Map<String, Object> payload = new HashMap<>();
                payload.put("database", databaseDisplayName);
                payload.put("table", tableName);
                payload.put("source", "schema_metadata");
                payload.put("document", document);
                payload.put("created_at", Instant.now().toString());

                Map<String, Object> point = new HashMap<>();
                point.put("id", UUID.randomUUID().toString());
                point.put("vector", vector);
                point.put("payload", payload);
                points.add(point);
            } catch (Exception e) {
                log.warn("表 {} schema 向量处理失败，忽略继续处理其他表。", tableName, e);
            }
        }

        if (points.isEmpty()) {
            return;
        }

        // 首次初始化采用“先删后建”，确保维度与当前 embedding 模型一致。
        int vectorSize = 3;
        Object vectorObj = points.get(0).get("vector");
        if (vectorObj instanceof List) {
            vectorSize = ((List<?>) vectorObj).size();
        }
        if (!rebuildCollection(vectorSize)) {
            return;
        }
        if (!upsertPoints(points)) {
            return;
        }
        initializedCollections.add(collectionName);
        log.info("已写入 {} 个表的 schema metadata 到 Qdrant collection {}。", points.size(), collectionName);
    }

    private List<String> getTableNames() {
        String sql =
                "SELECT TABLE_NAME " +
                "FROM INFORMATION_SCHEMA.TABLES " +
                "WHERE TABLE_TYPE = 'BASE TABLE' " +
                "ORDER BY TABLE_NAME";
        return databaseContextHolder.getCurrentJdbcTemplate().queryForList(sql, String.class);
    }

    private String buildTableDocument(String tableName) {
        StringBuilder document = new StringBuilder();
        document.append("Database: ").append(databaseDisplayName).append("\n");
        document.append("Table: ").append(tableName).append("\n");

        List<String> columns = databaseContextHolder.getCurrentJdbcTemplate().queryForList(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = ? ORDER BY ORDINAL_POSITION",
                String.class,
                tableName
        );
        if (!columns.isEmpty()) {
            document.append("Columns:\n");
            for (String column : columns) {
                document.append("- ").append(column).append("\n");
            }
        }

        String relationships = schemaService.getTableRelationships(tableName);
        if (relationships != null && !relationships.isBlank()) {
            document.append("Relationships:\n");
            document.append(relationships);
        }

        return document.toString().trim();
    }

    private String searchInQdrant(List<Double> vector) {
        // 只做一次向量检索，命中不到就回退到全量 schema。
        Map<String, Object> body = new HashMap<>();
        body.put("vector", vector);
        body.put("limit", 3);
        body.put("with_payload", true);

        Map<String, Object> response = restTemplate.postForObject(
                qdrantBaseUrl + "/collections/" + collectionName + "/points/search",
                body,
                Map.class
        );

        if (response == null || response.get("result") == null) {
            return schemaService.getSchema();
        }

        List<Object> results = (List<Object>) response.get("result");
        StringBuilder builder = new StringBuilder();
        Set<String> seenDocuments = new HashSet<>();
        List<String> recalledTables = new ArrayList<>();
        for (Object item : results) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> entry = (Map<?, ?>) item;
            Map<?, ?> payload = (Map<?, ?>) entry.get("payload");
            if (payload == null) {
                continue;
            }
            Object tableName = payload.get("table");
            Object document = payload.get("document");
            if (tableName != null && document != null) {
                String normalizedDocument = String.valueOf(document).trim();
                if (!seenDocuments.add(normalizedDocument)) {
                    continue;
                }
                recalledTables.add(String.valueOf(tableName));
                builder.append("Table: ")
                        .append(tableName)
                        .append("\n")
                        .append(normalizedDocument)
                        .append("\n\n");
            }
        }
        log.info("Qdrant 命中相关表: {}", recalledTables);
        return builder.isEmpty() ? schemaService.getSchema() : builder.toString();
    }

    private List<Double> embed(String text) {
        Map<String, Object> request = new HashMap<>();
        request.put("model", embeddingModel);
        request.put("input", text);

        Map<String, Object> response = restTemplate.postForObject(
                ollamaBaseUrl + "/api/embed",
                request,
                Map.class
        );
        if (response == null) {
            return List.of();
        }

        Object embeddings = response.get("embeddings");
        if (!(embeddings instanceof List)) {
            return List.of();
        }
        List<?> list = (List<?>) embeddings;
        if (list.isEmpty()) {
            return List.of();
        }

        Object firstEmbedding = list.get(0);
        if (!(firstEmbedding instanceof List)) {
            return List.of();
        }
        List<?> values = (List<?>) firstEmbedding;

        List<Double> vector = new ArrayList<>();
        for (Object value : values) {
            vector.add(((Number) value).doubleValue());
        }
        return vector;
    }

    private void refreshActiveDatabaseContext() {
        String activeDatabase = databaseContextHolder.getCurrentDatabase();
        this.databaseName = activeDatabase == null || activeDatabase.isBlank() ? (databaseName == null ? "Taobao" : databaseName) : activeDatabase;
        this.databaseDisplayName = this.databaseName;
        this.collectionName = databaseContextHolder.getCollectionName(this.databaseName);
    }

    private boolean rebuildCollection(int vectorSize) {
        try {
            deleteCollectionIfExists();
            Map<String, Object> body = new HashMap<>();
            Map<String, Object> vectors = new HashMap<>();
            vectors.put("size", vectorSize);
            vectors.put("distance", "Cosine");
            body.put("vectors", vectors);
            restTemplate.put(qdrantBaseUrl + "/collections/" + collectionName, body);
            log.info("Qdrant collection {} 已重建。", collectionName);
            return true;
        } catch (Exception e) {
            log.warn("准备 Qdrant collection {} 失败。", collectionName, e);
            return false;
        }
    }

    private void deleteCollectionIfExists() {
        try {
            restTemplate.delete(qdrantBaseUrl + "/collections/" + collectionName);
            log.info("已删除旧的 Qdrant collection {}，准备重建。", collectionName);
        } catch (HttpClientErrorException.NotFound ignored) {
            // collection does not exist yet
        } catch (Exception e) {
            log.debug("删除旧 Qdrant collection {} 失败，继续重建。collection={}", collectionName, collectionName, e);
        }
    }

    private boolean upsertPoints(List<Map<String, Object>> points) {
        try {
            Map<String, Object> request = new HashMap<>();
            request.put("points", points);
            restTemplate.put(
                    qdrantBaseUrl + "/collections/" + collectionName + "/points?wait=true",
                    request,
                    Map.class
            );
            return true;
        } catch (Exception e) {
            log.warn("写入 schema 向量到 Qdrant 失败，collection={}", collectionName, e);
            return false;
        }
    }
}
