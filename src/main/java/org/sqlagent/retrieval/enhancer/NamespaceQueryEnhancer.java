package org.sqlagent.retrieval.enhancer;

import java.time.LocalDateTime;
import java.util.List;

public interface NamespaceQueryEnhancer {

    boolean supports(String namespace);

    QueryEnhancement enhance(String namespace, String question);

    record QueryEnhancement(
            String normalizedQuestion,
            String questionForSopRetrieval,
            List<String> extraKeywords,
            List<LocalDateTime> timestamps,
            String reason) {}
}
