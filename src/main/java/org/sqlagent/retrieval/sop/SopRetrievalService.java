package org.sqlagent.retrieval.sop;

import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
public class SopRetrievalService {

    private final DefaultSopRetriever defaultSopRetriever;

    public SopRetrievalService(DefaultSopRetriever defaultSopRetriever) {
        this.defaultSopRetriever = defaultSopRetriever;
    }

    public SopRetrievalResult retrieveRelevantDatabaseSop(String databaseName, String question, int topN) {
        String normalized = databaseName == null ? "" : databaseName.trim().toLowerCase(Locale.ROOT);
        return defaultSopRetriever.retrieve(normalized, question, topN);
    }

    public String loadRelevantDatabaseSop(String databaseName, String question, int topN) {
        return retrieveRelevantDatabaseSop(databaseName, question, topN).context();
    }
}
