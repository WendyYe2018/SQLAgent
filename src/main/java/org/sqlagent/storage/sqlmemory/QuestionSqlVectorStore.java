package org.sqlagent.storage.sqlmemory;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

@Service
public class QuestionSqlVectorStore {

    private static final Logger log = LoggerFactory.getLogger(QuestionSqlVectorStore.class);

    @Value("${app.database-name:Taobao}")
    private String databaseName;

    @Value("${qdrant.base-url:http://localhost:6333}")
    private String qdrantBaseUrl;

    private final DatabaseContextHolder databaseContextHolder;
    private final RestTemplate restTemplate;
    private final EmbeddingModel embeddingModel;
    private final String embeddingModelName;

    // 只用于 question-sql 记忆；不承担 schema 召回
    private final Set<String> initializedQuestionSqlCollections = ConcurrentHashMap.newKeySet();
    private final Set<String> qdrantUnavailableCollections = ConcurrentHashMap.newKeySet();
    private final Map<String, List<QuestionSqlMemoryItem>> localQuestionSqlMemory = new ConcurrentHashMap<>();

    private String collectionName;
    private String databaseDisplayName;

    public QuestionSqlVectorStore(
            DatabaseContextHolder databaseContextHolder,
            @Value("${ollama.base-url:http://localhost:11434}") String ollamaBaseUrl,
            @Value("${ollama.embedding-model:nomic-embed-text}") String embeddingModelName,
            @Value("${ollama.timeout-seconds:300}") long timeoutSeconds) {
        this.databaseContextHolder = databaseContextHolder;
        this.embeddingModelName = embeddingModelName;
        this.embeddingModel = OllamaEmbeddingModel.builder()
                .baseUrl(ollamaBaseUrl)
                .modelName(embeddingModelName)
                .timeout(java.time.Duration.ofSeconds(timeoutSeconds))
                .build();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(500000);
        factory.setReadTimeout(1500000);
        this.restTemplate = new RestTemplate(factory);
    }

    public void setDatabaseName(String database) {
        if (database == null || database.isBlank()) {
            return;
        }
        this.databaseName = database.trim();
        this.databaseDisplayName = this.databaseName;
        this.collectionName = databaseContextHolder.getCollectionName(this.databaseName);
        log.info("Question-SQL 向量库切换：database={}，collection={}", this.databaseName, this.collectionName);
    }

    public List<Map<String, String>> searchSimilarQuestionSql(String question, int limit) {
        refreshActiveDatabaseContext();
        if (question == null || question.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, limit);
        String qaCollection = getQuestionSqlCollectionName();
        log.info("开始 Question-SQL 召回：collection={}，limit={}，question={}",
                qaCollection, safeLimit, preview(question, 120));

        List<Double> vector;
        try {
            vector = embed(question);
        } catch (Exception e) {
            log.warn("Question-SQL embedding 失败，回退本地召回：collection={}，reason={}", qaCollection, e.getMessage());
            return searchLocalQuestionSql(question, safeLimit);
        }
        if (vector.isEmpty()) {
            log.warn("Question-SQL embedding 为空，回退本地召回：collection={}", qaCollection);
            return searchLocalQuestionSql(question, safeLimit);
        }

        try {
            Map<String, Object> body = new HashMap<>();
            body.put("vector", vector);
            body.put("limit", safeLimit);
            body.put("with_payload", true);

            Map<String, Object> response = restTemplate.postForObject(
                    qdrantBaseUrl + "/collections/" + qaCollection + "/points/search",
                    body,
                    Map.class
            );
            if (response == null || response.get("result") == null) {
                log.warn("Qdrant 召回返回空结果，回退本地召回：collection={}", qaCollection);
                return searchLocalQuestionSql(question, safeLimit);
            }
            clearQdrantUnavailable(qaCollection);
            List<Map<String, String>> results = toQuestionSqlExamples((List<?>) response.get("result"));
            log.info("Qdrant Question-SQL 召回完成：collection={}，hits={}", qaCollection, results.size());
            return results;
        } catch (HttpClientErrorException.NotFound e) {
            log.warn("Qdrant 集合不存在，回退本地召回：collection={}", qaCollection);
            return searchLocalQuestionSql(question, safeLimit);
        } catch (ResourceAccessException e) {
            markQdrantUnavailable(qaCollection);
            log.warn("Qdrant 不可达，回退本地召回：collection={}，reason={}", qaCollection, e.getMessage());
            return searchLocalQuestionSql(question, safeLimit);
        } catch (Exception e) {
            log.warn("Qdrant 召回异常，回退本地召回：collection={}，reason={}", qaCollection, e.getMessage());
            return searchLocalQuestionSql(question, safeLimit);
        }
    }

    public void addQuestionSqlMemory(String question, String sql) {
        refreshActiveDatabaseContext();
        if (question == null || question.isBlank() || sql == null || sql.isBlank()) {
            return;
        }

        String normalizedQuestion = question.trim();
        String normalizedSql = sql.trim();
        String dedupQuestion = normalizeQuestionForDedup(normalizedQuestion);
        String dedupSql = normalizeSqlForDedup(normalizedSql);
        String qaCollection = getQuestionSqlCollectionName();

        // 先写本地，保证 Qdrant 异常时仍有记忆能力
        addLocalQuestionSqlMemory(qaCollection, normalizedQuestion, normalizedSql, dedupQuestion, dedupSql);
        log.info("Question-SQL 已写入本地记忆：collection={}，question={}，sql={}",
                qaCollection, preview(normalizedQuestion, 120), preview(normalizedSql, 240));

        List<Double> vector;
        try {
            vector = embed(normalizedQuestion);
        } catch (Exception e) {
            log.warn("Question-SQL 写入 Qdrant 前 embedding 失败：collection={}，reason={}", qaCollection, e.getMessage());
            return;
        }
        if (vector.isEmpty()) {
            log.warn("Question-SQL 写入 Qdrant 前 embedding 为空：collection={}", qaCollection);
            return;
        }

        try {
            ensureQuestionSqlCollection(qaCollection, vector.size());

            Map<String, Object> payload = new HashMap<>();
            payload.put("database", databaseDisplayName);
            payload.put("source", "question_sql");
            payload.put("question", normalizedQuestion);
            payload.put("sql", normalizedSql);
            payload.put("created_at", Instant.now().toString());

            Map<String, Object> point = new HashMap<>();
            point.put("id", buildDeterministicPointId(qaCollection, dedupQuestion, dedupSql));
            point.put("vector", vector);
            point.put("payload", payload);

            Map<String, Object> request = new HashMap<>();
            request.put("points", List.of(point));

            restTemplate.put(
                    qdrantBaseUrl + "/collections/" + qaCollection + "/points?wait=true",
                    request,
                    Map.class
            );
            clearQdrantUnavailable(qaCollection);
            log.info("Question-SQL 已写入 Qdrant：collection={}，vectorSize={}", qaCollection, vector.size());
        } catch (ResourceAccessException e) {
            markQdrantUnavailable(qaCollection);
            log.warn("Qdrant 不可达，Question-SQL 仅保留本地记忆：collection={}，reason={}", qaCollection, e.getMessage());
        } catch (Exception e) {
            log.warn("Question-SQL 写入 Qdrant 失败，保留本地记忆：collection={}，reason={}", qaCollection, e.getMessage());
        }
    }

    private List<Map<String, String>> toQuestionSqlExamples(List<?> results) {
        List<Map<String, String>> examples = new ArrayList<>();
        for (Object item : results) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            if (!(entry.get("payload") instanceof Map<?, ?> payload)) {
                continue;
            }
            String storedQuestion = payload.get("question") == null ? "" : String.valueOf(payload.get("question")).trim();
            String storedSql = payload.get("sql") == null ? "" : String.valueOf(payload.get("sql")).trim();
            if (storedQuestion.isBlank() || storedSql.isBlank()) {
                continue;
            }
            Map<String, String> row = new HashMap<>();
            row.put("question", storedQuestion);
            row.put("sql", storedSql);
            examples.add(row);
        }
        return examples;
    }

    private void addLocalQuestionSqlMemory(String qaCollection, String question, String sql, String normalizedQuestion, String normalizedSql) {
        List<QuestionSqlMemoryItem> bucket = localQuestionSqlMemory.computeIfAbsent(qaCollection, key -> new ArrayList<>());
        synchronized (bucket) {
            bucket.removeIf(item -> item.normalizedQuestion.equals(normalizedQuestion) && item.normalizedSql.equals(normalizedSql));
            bucket.add(new QuestionSqlMemoryItem(question, sql, normalizedQuestion, normalizedSql, Instant.now().toEpochMilli()));
            int keep = 200;
            if (bucket.size() > keep) {
                bucket.subList(0, bucket.size() - keep).clear();
            }
        }
    }

    private List<Map<String, String>> searchLocalQuestionSql(String question, int limit) {
        String qaCollection = getQuestionSqlCollectionName();
        List<QuestionSqlMemoryItem> bucket = localQuestionSqlMemory.get(qaCollection);
        if (bucket == null || bucket.isEmpty()) {
            log.info("本地 Question-SQL 召回为空：collection={}", qaCollection);
            return List.of();
        }

        String normalizedQuestion = question.trim().toLowerCase();
        List<QuestionSqlMemoryItem> snapshot;
        synchronized (bucket) {
            snapshot = new ArrayList<>(bucket);
        }

        List<Map<String, String>> rows = snapshot.stream()
                .sorted(Comparator
                        .comparingInt((QuestionSqlMemoryItem item) -> lexicalScore(normalizedQuestion, item.question))
                        .reversed()
                        .thenComparingLong(item -> item.createdAtMillis)
                        .reversed())
                .limit(Math.max(1, limit))
                .map(item -> {
                    Map<String, String> row = new HashMap<>();
                    row.put("question", item.question);
                    row.put("sql", item.sql);
                    return row;
                })
                .collect(Collectors.toList());
        log.info("本地 Question-SQL 召回完成：collection={}，hits={}", qaCollection, rows.size());
        return rows;
    }

    private int lexicalScore(String source, String target) {
        if (source == null || source.isBlank() || target == null || target.isBlank()) {
            return 0;
        }
        int score = 0;
        String normalizedTarget = target.toLowerCase();
        for (String token : source.split("\\s+")) {
            if (!token.isBlank() && normalizedTarget.contains(token)) {
                score++;
            }
        }
        return score;
    }

    private String getQuestionSqlCollectionName() {
        return collectionName + "_qa";
    }

    private void ensureQuestionSqlCollection(String qaCollection, int vectorSize) {
        if (initializedQuestionSqlCollections.contains(qaCollection)) {
            return;
        }
        try {
            Map<String, Object> body = new HashMap<>();
            Map<String, Object> vectors = new HashMap<>();
            vectors.put("size", vectorSize);
            vectors.put("distance", "Cosine");
            body.put("vectors", vectors);
            restTemplate.put(qdrantBaseUrl + "/collections/" + qaCollection, body);
            log.info("创建 Question-SQL Qdrant 集合：collection={}，vectorSize={}", qaCollection, vectorSize);
        } catch (HttpClientErrorException.Conflict ignored) {
            log.debug("Question-SQL Qdrant 集合已存在：collection={}", qaCollection);
        } finally {
            initializedQuestionSqlCollections.add(qaCollection);
        }
    }

    private void refreshActiveDatabaseContext() {
        String activeDatabase = databaseContextHolder.getCurrentDatabase();
        this.databaseName = (activeDatabase == null || activeDatabase.isBlank())
                ? (databaseName == null ? "Taobao" : databaseName)
                : activeDatabase;
        this.databaseDisplayName = this.databaseName;
        this.collectionName = databaseContextHolder.getCollectionName(this.databaseName);
    }

    private List<Double> embed(String text) {
        Response<Embedding> response = embeddingModel.embed(text);
        if (response == null || response.content() == null) {
            return List.of();
        }

        float[] values = response.content().vector();
        if (values == null || values.length == 0) {
            return List.of();
        }

        List<Double> vector = new ArrayList<>();
        for (float value : values) {
            vector.add((double) value);
        }
        log.debug("Embedding 完成：model={}，textPreview={}，vectorSize={}",
                embeddingModelName, preview(text, 100), vector.size());
        return vector;
    }

    private void markQdrantUnavailable(String collection) {
        qdrantUnavailableCollections.add(collection);
        log.warn("标记 Qdrant 不可用：collection={}", collection);
    }

    private void clearQdrantUnavailable(String collection) {
        qdrantUnavailableCollections.remove(collection);
    }

    private String preview(String text, int maxLength) {
        if (text == null) {
            return "null";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...(truncated)";
    }

    private String normalizeQuestionForDedup(String question) {
        if (question == null) {
            return "";
        }
        return question.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private String normalizeSqlForDedup(String sql) {
        if (sql == null) {
            return "";
        }
        String normalized = sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        while (normalized.endsWith(";")) {
            normalized = normalized.substring(0, normalized.length() - 1).trim();
        }
        return normalized;
    }

    private String buildDeterministicPointId(String collection, String normalizedQuestion, String normalizedSql) {
        String raw = collection + "|" + normalizedQuestion + "|" + normalizedSql;
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static class QuestionSqlMemoryItem {
        private final String question;
        private final String sql;
        private final String normalizedQuestion;
        private final String normalizedSql;
        private final long createdAtMillis;

        private QuestionSqlMemoryItem(
                String question,
                String sql,
                String normalizedQuestion,
                String normalizedSql,
                long createdAtMillis) {
            this.question = question;
            this.sql = sql;
            this.normalizedQuestion = normalizedQuestion;
            this.normalizedSql = normalizedSql;
            this.createdAtMillis = createdAtMillis;
        }
    }
}
