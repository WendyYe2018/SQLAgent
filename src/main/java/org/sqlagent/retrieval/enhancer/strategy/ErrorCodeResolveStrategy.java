package org.sqlagent.retrieval.enhancer.strategy;

import java.util.List;

public interface ErrorCodeResolveStrategy {

    ErrorCodeResolveResult resolve(String normalizedQuestion, List<IncidentWindow> windows);

    record ErrorCodeResolveResult(
            List<String> errorCodes,
            String reason) {}
}
