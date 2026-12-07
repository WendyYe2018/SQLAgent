package org.sqlagent.retrieval.enhancer.strategy;

import java.time.LocalDateTime;

public record IncidentWindow(
        LocalDateTime incidentTime,
        LocalDateTime startTime,
        LocalDateTime endTime) {}
