package org.sqlagent.retrieval.prompt;

import org.springframework.stereotype.Service;

@Service
public class PromptRoutingService {

    public PromptRoutingDecision decide(double sopScore, double metadataScore, double memoryScore) {
        if (sopScore >= 0.65d) {
            return new PromptRoutingDecision(
                    PromptRoute.SOP_FIRST,
                    sopScore,
                    metadataScore,
                    memoryScore,
                    false,
                    "sop_high_memory_forced_off"
            );
        }

        if (metadataScore >= 0.50d) {
            boolean useMemory = memoryScore >= 0.60d;
            return new PromptRoutingDecision(
                    PromptRoute.METADATA_FIRST,
                    sopScore,
                    metadataScore,
                    memoryScore,
                    useMemory,
                    useMemory ? "metadata_high_with_memory" : "metadata_high_memory_off"
            );
        }

        return new PromptRoutingDecision(
                PromptRoute.MEMORY_FALLBACK,
                sopScore,
                metadataScore,
                memoryScore,
                memoryScore > 0,
                "fallback_to_memory"
        );
    }

    public enum PromptRoute {
        SOP_FIRST,
        METADATA_FIRST,
        MEMORY_FALLBACK
    }

    public record PromptRoutingDecision(
            PromptRoute route,
            double sopScore,
            double metadataScore,
            double memoryScore,
            boolean useMemoryExamples,
            String reason) {}
}
