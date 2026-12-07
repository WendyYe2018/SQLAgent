package org.sqlagent.retrieval.prompt;

import org.sqlagent.config.NamespaceDdlCatalog;
import org.springframework.stereotype.Service;

@Service
public class PromptRoutingService {

    public PromptRoutingDecision decide(
            String namespace,
            double sopScore,
            double metadataScore,
            double memoryScore,
            NamespaceDdlCatalog.RoutingWeights weights) {
        double normalizedSop = clampScore(sopScore);
        double normalizedDdl = clampScore(metadataScore);
        double normalizedExample = clampScore(memoryScore);
        double sopWeighted = normalizedSop * sanitizeWeight(weights.sopWeight());
        double ddlWeighted = normalizedDdl * sanitizeWeight(weights.ddlWeight());
        double exampleWeighted = normalizedExample * sanitizeWeight(weights.exampleWeight());

        if (normalizedSop > 0.05d && sopWeighted >= Math.max(ddlWeighted, exampleWeighted)) {
            return new PromptRoutingDecision(
                    PromptRoute.SOP_FIRST,
                    sopScore,
                    metadataScore,
                    memoryScore,
                    false,
                    "namespace=" + namespace + ", weighted_sop_first"
            );
        }

        boolean useExamples = normalizedExample > 0d && exampleWeighted >= 0.01d;
        return new PromptRoutingDecision(
                PromptRoute.DDL_MEMORY_FALLBACK,
                sopScore,
                metadataScore,
                memoryScore,
                useExamples,
                useExamples
                        ? "namespace=" + namespace + ", weighted_ddl_memory"
                        : "namespace=" + namespace + ", weighted_ddl_only"
        );
    }

    private double clampScore(double score) {
        if (Double.isNaN(score) || Double.isInfinite(score)) {
            return 0d;
        }
        return Math.max(0d, Math.min(1d, score));
    }

    private double sanitizeWeight(double weight) {
        if (Double.isNaN(weight) || Double.isInfinite(weight) || weight < 0d) {
            return 0d;
        }
        return weight;
    }

    public enum PromptRoute {
        SOP_FIRST,
        DDL_MEMORY_FALLBACK
    }

    public record PromptRoutingDecision(
            PromptRoute route,
            double sopScore,
            double metadataScore,
            double memoryScore,
            boolean useMemoryExamples,
            String reason) {}
}
