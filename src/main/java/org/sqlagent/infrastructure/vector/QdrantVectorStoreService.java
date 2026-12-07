package org.sqlagent.infrastructure.vector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class QdrantVectorStoreService {

    private static final Logger log = LoggerFactory.getLogger(QdrantVectorStoreService.class);

    @Value("${qdrant.base-url:http://localhost:6333}")
    private String qdrantBaseUrl;

    private final RestTemplate restTemplate;

    public QdrantVectorStoreService() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(500000);
        factory.setReadTimeout(1500000);
        this.restTemplate = new RestTemplate(factory);
    }

    public void ensureCollection(String collectionName, int vectorSize) {
        if (collectionName == null || collectionName.isBlank() || vectorSize <= 0) {
            return;
        }
        try {
            Map<String, Object> body = new HashMap<>();
            Map<String, Object> vectors = new HashMap<>();
            vectors.put("size", vectorSize);
            vectors.put("distance", "Cosine");
            body.put("vectors", vectors);
            restTemplate.put(qdrantBaseUrl + "/collections/" + collectionName, body);
        } catch (HttpClientErrorException.Conflict ignored) {
            log.debug("Qdrant 集合已存在：collection={}", collectionName);
        }
    }

    public void upsert(String collectionName, List<VectorPoint> points) {
        if (collectionName == null || collectionName.isBlank() || points == null || points.isEmpty()) {
            return;
        }
        List<Map<String, Object>> requestPoints = new ArrayList<>();
        for (VectorPoint point : points) {
            if (point == null || point.id() == null || point.id().isBlank() || point.vector() == null || point.vector().isEmpty()) {
                continue;
            }
            Map<String, Object> rawPoint = new HashMap<>();
            rawPoint.put("id", point.id());
            rawPoint.put("vector", point.vector());
            rawPoint.put("payload", point.payload() == null ? Map.of() : point.payload());
            requestPoints.add(rawPoint);
        }
        if (requestPoints.isEmpty()) {
            return;
        }
        Map<String, Object> request = new HashMap<>();
        request.put("points", requestPoints);
        restTemplate.put(qdrantBaseUrl + "/collections/" + collectionName + "/points?wait=true", request);
    }

    public List<SearchHit> search(String collectionName, List<Double> vector, int limit, boolean withPayload) {
        if (collectionName == null || collectionName.isBlank() || vector == null || vector.isEmpty() || limit <= 0) {
            return List.of();
        }
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("vector", vector);
            body.put("limit", limit);
            body.put("with_payload", withPayload);

            Map<String, Object> response = restTemplate.postForObject(
                    qdrantBaseUrl + "/collections/" + collectionName + "/points/search",
                    body,
                    Map.class
            );
            if (response == null || !(response.get("result") instanceof List<?> results)) {
                return List.of();
            }
            List<SearchHit> hits = new ArrayList<>();
            for (Object item : results) {
                if (!(item instanceof Map<?, ?> entry)) {
                    continue;
                }
                Object scoreObject = entry.get("score");
                double score = scoreObject instanceof Number number ? number.doubleValue() : 0d;
                Map<String, Object> payload = Map.of();
                if (entry.get("payload") instanceof Map<?, ?> rawPayload) {
                    Map<String, Object> parsed = new HashMap<>();
                    for (Map.Entry<?, ?> payloadEntry : rawPayload.entrySet()) {
                        if (payloadEntry.getKey() != null) {
                            parsed.put(String.valueOf(payloadEntry.getKey()), payloadEntry.getValue());
                        }
                    }
                    payload = parsed;
                }
                hits.add(new SearchHit(score, payload));
            }
            return hits;
        } catch (HttpClientErrorException.NotFound e) {
            return List.of();
        } catch (ResourceAccessException e) {
            log.warn("Qdrant 不可达：collection={}，reason={}", collectionName, e.getMessage());
            return List.of();
        } catch (Exception e) {
            log.warn("Qdrant 检索异常：collection={}，reason={}", collectionName, e.getMessage());
            return List.of();
        }
    }

    public record VectorPoint(String id, List<Double> vector, Map<String, Object> payload) {}

    public record SearchHit(double score, Map<String, Object> payload) {}
}
