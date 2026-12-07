package org.sqlagent.retrieval.sop;

public record SopRetrievalResult(
        String context,
        double confidence,
        int topScore,
        int secondScore,
        int selectedCount,
        String selectedFileNames) {}
