package org.sqlagent.storage.sop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.sqlagent.infrastructure.ai.OllamaEmbeddingService;
import org.sqlagent.infrastructure.vector.QdrantVectorStoreService;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class SopDocumentStore {

    private static final Logger log = LoggerFactory.getLogger(SopDocumentStore.class);
    private static final Pattern PAYLOAD_KEYWORD_PATTERN = Pattern.compile("(?im)^\\s*keyword\\s*[:：]\\s*(.+)$");

    @Value("${app.retrieval.sop.qdrant-collection-suffix:_sop}")
    private String sopCollectionSuffix;

    private final OllamaEmbeddingService embeddingService;
    private final QdrantVectorStoreService qdrantVectorStoreService;
    private final Map<String, String> syncedSignature = new ConcurrentHashMap<>();

    public SopDocumentStore(
            OllamaEmbeddingService embeddingService,
            QdrantVectorStoreService qdrantVectorStoreService) {
        this.embeddingService = embeddingService;
        this.qdrantVectorStoreService = qdrantVectorStoreService;
    }

    public List<SopDocument> loadByDatabase(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return List.of();
        }
        String normalized = databaseName.trim().toLowerCase(Locale.ROOT);
        String pattern = "classpath*:rag/" + normalized + "/*.txt";

        try {
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            Resource[] resources = resolver.getResources(pattern);
            if (resources == null || resources.length == 0) {
                return List.of();
            }

            List<SopDocument> docs = new ArrayList<>();
            for (Resource resource : resources) {
                if (!resource.exists()) {
                    continue;
                }
                byte[] bytes = resource.getInputStream().readAllBytes();
                String content = new String(bytes, StandardCharsets.UTF_8);
                String fileName = resource.getFilename() == null ? "" : resource.getFilename();
                docs.add(new SopDocument(fileName, content));
            }
            syncToQdrant(normalized, docs);
            return docs;
        } catch (Exception e) {
            log.warn("加载 SOP 文档失败：database={}，pattern={}", normalized, pattern, e);
            return List.of();
        }
    }

    public Map<String, Double> searchDenseScores(String databaseName, String question, int limit) {
        if (databaseName == null || databaseName.isBlank() || question == null || question.isBlank() || limit <= 0) {
            return Map.of();
        }
        String normalized = databaseName.trim().toLowerCase(Locale.ROOT);
        List<Double> queryVector;
        try {
            queryVector = embeddingService.embedAsDouble(question);
        } catch (Exception e) {
            log.warn("SOP 问题向量化失败：database={}，reason={}", normalized, e.getMessage());
            return Map.of();
        }
        if (queryVector.isEmpty()) {
            return Map.of();
        }

        String collectionName = getSopCollectionName(normalized);
        List<QdrantVectorStoreService.SearchHit> hits = qdrantVectorStoreService.search(
                collectionName,
                queryVector,
                limit,
                true
        );
        if (hits.isEmpty()) {
            return Map.of();
        }

        Map<String, Double> scores = new HashMap<>();
        for (QdrantVectorStoreService.SearchHit hit : hits) {
            if (hit.payload() == null) {
                continue;
            }
            Object fileNameValue = hit.payload().get("file_name");
            if (fileNameValue == null) {
                continue;
            }
            String fileName = String.valueOf(fileNameValue).trim().toLowerCase(Locale.ROOT);
            if (fileName.isBlank()) {
                continue;
            }
            double normalizedScore = normalizeQdrantScore(hit.score());
            scores.merge(fileName, normalizedScore, Math::max);
        }
        return scores;
    }

    private void syncToQdrant(String databaseName, List<SopDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        String signature = buildSignature(docs);
        if (signature.equals(syncedSignature.get(databaseName))) {
            return;
        }

        String collectionName = getSopCollectionName(databaseName);
        List<QdrantVectorStoreService.VectorPoint> points = new ArrayList<>();
        int vectorSize = 0;
        for (SopDocument doc : docs) {
            String fileName = doc.fileName() == null ? "" : doc.fileName().trim();
            String text = doc.content() == null ? "" : doc.content().trim();
            if (fileName.isBlank() || text.isBlank()) {
                continue;
            }
            try {
                List<Double> vector = embeddingService.embedAsDouble(text);
                if (vector.isEmpty()) {
                    continue;
                }
                vectorSize = vector.size();
                Set<String> keyWords = extractPayloadKeywords(fileName, text);

                Map<String, Object> payload = new HashMap<>();
                payload.put("database", databaseName);
                payload.put("source", "sop");
                payload.put("file_name", fileName);
                payload.put("text", text);
                payload.put("KeyWord", new ArrayList<>(keyWords));
                payload.put("updated_at", Instant.now().toString());

                String pointId = buildPointId(databaseName, fileName, text);
                points.add(new QdrantVectorStoreService.VectorPoint(pointId, vector, payload));
            } catch (Exception e) {
                log.warn("SOP 文档向量化失败：database={}，file={}，reason={}", databaseName, fileName, e.getMessage());
            }
        }
        if (points.isEmpty() || vectorSize <= 0) {
            return;
        }

        try {
            qdrantVectorStoreService.ensureCollection(collectionName, vectorSize);
            qdrantVectorStoreService.upsert(collectionName, points);
            syncedSignature.put(databaseName, signature);
            log.info("SOP 已写入 Qdrant：database={}，collection={}，docs={}", databaseName, collectionName, points.size());
        } catch (Exception e) {
            log.warn("SOP 写入 Qdrant 失败：database={}，collection={}，reason={}", databaseName, collectionName, e.getMessage());
        }
    }

    private String buildSignature(List<SopDocument> docs) {
        return docs.stream()
                .sorted(Comparator.comparing(d -> d.fileName() == null ? "" : d.fileName()))
                .map(d -> {
                    String fileName = d.fileName() == null ? "" : d.fileName();
                    String content = d.content() == null ? "" : d.content();
                    return fileName + "|" + content.length() + "|" + content.hashCode();
                })
                .collect(Collectors.joining("||"));
    }

    private String getSopCollectionName(String databaseName) {
        String suffix = (sopCollectionSuffix == null || sopCollectionSuffix.isBlank()) ? "_sop" : sopCollectionSuffix.trim();
        return databaseName + suffix;
    }

    private String buildPointId(String databaseName, String fileName, String text) {
        String raw = databaseName + "|" + fileName + "|" + text.hashCode() + "|" + text.length();
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private Set<String> extractPayloadKeywords(String fileName, String content) {
        Set<String> keywords = new LinkedHashSet<>();
        String stem = fileName == null ? "" : fileName.replaceFirst("(?i)\\.txt$", "").trim().toLowerCase(Locale.ROOT);
        if (!stem.isBlank()) {
            keywords.add(stem);
        }
        Matcher matcher = PAYLOAD_KEYWORD_PATTERN.matcher(content == null ? "" : content);
        while (matcher.find()) {
            String line = matcher.group(1);
            if (line == null || line.isBlank()) {
                continue;
            }
            String[] parts = line.split("[,，;；|\\s]+");
            for (String part : parts) {
                String token = normalizeKeyword(part);
                if (!token.isBlank()) {
                    keywords.add(token);
                }
            }
        }
        return keywords;
    }

    private String normalizeKeyword(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\u4e00-\\u9fa5]+", "").trim();
    }

    private double normalizeQdrantScore(double rawScore) {
        if (Double.isNaN(rawScore) || Double.isInfinite(rawScore)) {
            return 0d;
        }
        if (rawScore < 0d) {
            return Math.max(0d, Math.min(1d, (rawScore + 1d) / 2d));
        }
        return Math.max(0d, Math.min(1d, rawScore));
    }

    public record SopDocument(String fileName, String content) {}
}
