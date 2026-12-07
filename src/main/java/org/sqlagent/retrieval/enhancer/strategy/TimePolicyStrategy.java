package org.sqlagent.retrieval.enhancer.strategy;

import java.time.LocalDateTime;
import java.util.List;

public interface TimePolicyStrategy {

    TimePolicyResult apply(String normalizedQuestion);

    record TimePolicyResult(
            List<IncidentWindow> windows,
            List<LocalDateTime> incidentTimes,
            String reason) {}
}
