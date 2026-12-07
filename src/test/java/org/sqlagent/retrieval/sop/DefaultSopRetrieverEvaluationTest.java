package org.sqlagent.retrieval.sop;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.sqlagent.storage.sop.SopDocumentStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DefaultSopRetrieverEvaluationTest {

    @Test
    void shouldMatchGoldenSopRankingCases() throws Exception {
        List<SopEvalCase> cases = loadCases("eval/ssis-sop-golden.json");
        assertTrue(!cases.isEmpty(), "golden cases should not be empty");

        for (SopEvalCase c : cases) {
            SopDocumentStore store = mock(SopDocumentStore.class);
            DefaultSopRetriever retriever = new DefaultSopRetriever(store);

            ReflectionTestUtils.setField(retriever, "sparseWeight", c.sparseWeight());
            ReflectionTestUtils.setField(retriever, "denseWeight", c.denseWeight());
            ReflectionTestUtils.setField(retriever, "minHybridScore", c.minHybridScore());
            ReflectionTestUtils.setField(retriever, "keywordBoost", c.keywordBoost());

            List<SopDocumentStore.SopDocument> docs = new ArrayList<>();
            for (SopDoc doc : c.docs()) {
                docs.add(new SopDocumentStore.SopDocument(doc.fileName(), doc.content()));
            }
            when(store.loadByDatabase(c.namespace().toLowerCase(Locale.ROOT))).thenReturn(docs);
            when(store.searchDenseScores(eq(c.namespace().toLowerCase(Locale.ROOT)), eq(c.question()), anyInt()))
                    .thenReturn(c.denseScores());

            SopRetrievalResult result = retriever.retrieve(c.namespace(), c.question(), c.topN());
            String actualTop = firstFile(result.selectedFileNames());
            assertEquals(c.expectedTopFile(), actualTop, "top sop mismatch, case=" + c.id());
            assertEquals(c.expectedRouteHint(), result.confidence() > 0.05d ? "SOP_FIRST" : "DDL_MEMORY_FALLBACK",
                    "route hint mismatch, case=" + c.id());
        }
    }

    private List<SopEvalCase> loadCases(String classpath) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(classpath)) {
            if (is == null) {
                return List.of();
            }
            return mapper.readValue(is, new TypeReference<>() {});
        }
    }

    private String firstFile(String csv) {
        if (csv == null || csv.isBlank()) {
            return "";
        }
        String[] parts = csv.split(",");
        return parts.length == 0 ? "" : parts[0].trim();
    }

    private record SopEvalCase(
            String id,
            String namespace,
            String question,
            int topN,
            double sparseWeight,
            double denseWeight,
            double minHybridScore,
            int keywordBoost,
            List<SopDoc> docs,
            Map<String, Double> denseScores,
            String expectedTopFile,
            String expectedRouteHint) {}

    private record SopDoc(String fileName, String content) {}
}
