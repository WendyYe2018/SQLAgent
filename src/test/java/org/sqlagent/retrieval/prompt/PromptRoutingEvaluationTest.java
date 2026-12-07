package org.sqlagent.retrieval.prompt;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.sqlagent.config.NamespaceDdlCatalog;

import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptRoutingEvaluationTest {

    @Test
    void shouldMatchGoldenRoutingCases() throws Exception {
        List<RoutingEvalCase> cases = loadCases("eval/ssis-routing-golden.json");
        assertTrue(!cases.isEmpty(), "routing golden cases should not be empty");
        PromptRoutingService service = new PromptRoutingService();

        for (RoutingEvalCase c : cases) {
            PromptRoutingService.PromptRoutingDecision decision = service.decide(
                    c.namespace(),
                    c.sopScore(),
                    c.metadataScore(),
                    c.memoryScore(),
                    new NamespaceDdlCatalog.RoutingWeights(c.sopWeight(), c.ddlWeight(), c.exampleWeight())
            );
            assertEquals(c.expectedRoute(), decision.route().name(), "route mismatch, case=" + c.id());
            assertEquals(c.expectedUseMemory(), decision.useMemoryExamples(), "useMemory mismatch, case=" + c.id());
        }
    }

    private List<RoutingEvalCase> loadCases(String classpath) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(classpath)) {
            if (is == null) {
                return List.of();
            }
            return mapper.readValue(is, new TypeReference<>() {});
        }
    }

    private record RoutingEvalCase(
            String id,
            String namespace,
            double sopScore,
            double metadataScore,
            double memoryScore,
            double sopWeight,
            double ddlWeight,
            double exampleWeight,
            String expectedRoute,
            boolean expectedUseMemory) {}
}
