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

        return new PromptRoutingDecision(
                PromptRoute.DDL_MEMORY_FALLBACK,
                sopScore,
                metadataScore,
                memoryScore,
                memoryScore > 0,
                memoryScore > 0 ? "sop_low_use_ddl_and_memory" : "sop_low_ddl_only"
        );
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
