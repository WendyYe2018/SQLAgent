package org.sqlagent.infrastructure.ai;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Service
public class OllamaEmbeddingService {

    private final EmbeddingModel embeddingModel;

    public OllamaEmbeddingService(
            @Value("${ollama.base-url:http://localhost:11434}") String ollamaBaseUrl,
            @Value("${ollama.embedding-model:nomic-embed-text}") String embeddingModelName,
            @Value("${ollama.timeout-seconds:300}") long timeoutSeconds) {
        this.embeddingModel = OllamaEmbeddingModel.builder()
                .baseUrl(ollamaBaseUrl)
                .modelName(embeddingModelName)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .build();
    }

    public List<Double> embedAsDouble(String text) {
        Response<Embedding> response = embeddingModel.embed(text);
        if (response == null || response.content() == null || response.content().vector() == null) {
            return List.of();
        }
        float[] raw = response.content().vector();
        List<Double> vector = new ArrayList<>(raw.length);
        for (float value : raw) {
            vector.add((double) value);
        }
        return vector;
    }
}
