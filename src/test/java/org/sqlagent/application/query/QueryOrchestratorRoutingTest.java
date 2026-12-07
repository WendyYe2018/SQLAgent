package org.sqlagent.application.query;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.sqlagent.config.NamespaceDdlCatalog;
import org.sqlagent.db.SqlExecutor;
import org.sqlagent.infrastructure.ai.LlmGateway;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;
import org.sqlagent.infrastructure.trace.PromptTraceStore;
import org.sqlagent.retrieval.enhancer.NamespaceQueryEnhancer;
import org.sqlagent.retrieval.prompt.PromptContextAssembler;
import org.sqlagent.retrieval.prompt.PromptRoutingService;
import org.sqlagent.retrieval.prompt.PromptTemplateService;
import org.sqlagent.retrieval.sop.SopRetrievalResult;
import org.sqlagent.retrieval.sop.SopRetrievalService;
import org.sqlagent.retrieval.sqlmemory.QuestionSqlMemoryService;
import org.sqlagent.storage.metadata.DatabaseMetadataService;
import org.sqlagent.storage.sqlmemory.QuestionSqlVectorStore;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QueryOrchestratorRoutingTest {

    @Mock
    private DatabaseMetadataService databaseMetadataService;
    @Mock
    private PromptTemplateService promptTemplateService;
    @Mock
    private SqlExecutor sqlExecutor;
    @Mock
    private QuestionSqlVectorStore questionSqlVectorStore;
    @Mock
    private SopRetrievalService sopRetrievalService;
    @Mock
    private DatabaseContextHolder databaseContextHolder;
    @Mock
    private QuestionSqlMemoryService questionSqlMemoryService;
    @Mock
    private PromptTraceStore promptTraceStore;
    @Mock
    private LlmGateway llmGateway;
    @Mock
    private NamespaceDdlCatalog namespaceDdlCatalog;
    @Mock
    private NamespaceQueryEnhancer ssisEnhancer;

    private QueryOrchestrator orchestrator;
    private final PromptContextAssembler promptContextAssembler = new PromptContextAssembler();
    private final PromptRoutingService promptRoutingService = new PromptRoutingService();

    @BeforeEach
    void setUp() {
        orchestrator = new QueryOrchestrator(
                databaseMetadataService,
                promptTemplateService,
                sqlExecutor,
                promptContextAssembler,
                promptRoutingService,
                questionSqlVectorStore,
                sopRetrievalService,
                databaseContextHolder,
                questionSqlMemoryService,
                promptTraceStore,
                llmGateway,
                namespaceDdlCatalog,
                List.of(ssisEnhancer)
        );
    }

    @Test
    void shouldRouteToSopFirstAndPersistSelectedSopForSsisAlertQuestion() {
        String question = "SSIS 2024-11-01 这天有错误报警  怎么回事";
        NamespaceQueryEnhancer.QueryEnhancement enhancement = new NamespaceQueryEnhancer.QueryEnhancement(
                question,
                "error code around incident time for ssis alert",
                List.of("WORKER_ALLOCATION_FAILED"),
                List.of(LocalDateTime.of(2026, 12, 7, 12, 0)),
                "ssis_time_error_strategy"
        );

        when(namespaceDdlCatalog.resolve("ssis"))
                .thenReturn(new NamespaceDdlCatalog.NamespaceSelection("ssis", "SSISDB", List.of("SSISIR_ErrorSummary")));
        when(namespaceDdlCatalog.resolveRoutingWeights("ssis"))
                .thenReturn(new NamespaceDdlCatalog.RoutingWeights(0.7d, 0.2d, 0.1d));
        when(databaseContextHolder.getCurrentDatabase()).thenReturn("SSISDB");

        when(ssisEnhancer.supports("ssis")).thenReturn(true);
        when(ssisEnhancer.enhance("ssis", question)).thenReturn(enhancement);

        when(promptTemplateService.loadNamespaceSystemPrompt("ssis")).thenReturn("namespace-system-rules");
        when(promptTemplateService.loadPrompt("sql-generation.txt")).thenReturn(
                "{{namespace_system_prompt}}\n{{schema}}\n{{question_sql_examples_section}}\n{{sop_context}}\nQ:{{question}}\n{{retry_context}}"
        );
        when(databaseMetadataService.getSchema()).thenReturn("Table: SSISIR_ErrorSummary\nColumns:\n- ErrorCode (nvarchar)");
        when(sopRetrievalService.retrieveRelevantDatabaseSop("ssis", enhancement.questionForSopRetrieval(), 3))
                .thenReturn(new SopRetrievalResult(
                        "SOP File: ssis_worker_allocation_failed.txt\nAction: check IR capacity",
                        0.92d,
                        92,
                        61,
                        1,
                        "ssis_worker_allocation_failed.txt"
                ));
        when(questionSqlMemoryService.retrieveExamples(question, 2))
                .thenReturn(new QuestionSqlMemoryService.ExampleRetrievalResult("1. Question: x\n   SQL: select 1", 1, 0.55d));
        when(promptTraceStore.savePromptTrace(anyString(), anyString(), anyDouble(), anyDouble(), anyDouble(), anyString(), anyBoolean(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("trace-1");
        when(llmGateway.generate(anyString())).thenReturn("select 1");

        orchestrator.setActiveDatabase("ssis");
        String sql = orchestrator.generateSql(question);

        assertEquals("select 1", sql);

        ArgumentCaptor<String> routeCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> useMemoryCaptor = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> sopFileCaptor = ArgumentCaptor.forClass(String.class);

        verify(promptTraceStore).savePromptTrace(
                eq(question),
                eq("SSISDB"),
                anyDouble(),
                anyDouble(),
                anyDouble(),
                routeCaptor.capture(),
                useMemoryCaptor.capture(),
                promptCaptor.capture(),
                sopFileCaptor.capture(),
                anyString(),
                anyString(),
                anyString()
        );

        assertEquals("SOP_FIRST", routeCaptor.getValue());
        assertFalse(useMemoryCaptor.getValue());
        assertEquals("ssis_worker_allocation_failed.txt", sopFileCaptor.getValue());
        assertTrue(promptCaptor.getValue().contains("Table: SSISIR_ErrorSummary"));
        assertTrue(promptCaptor.getValue().contains("SOP File: ssis_worker_allocation_failed.txt"));
        assertTrue(promptCaptor.getValue().contains(question));
        verify(sopRetrievalService).retrieveRelevantDatabaseSop("ssis", enhancement.questionForSopRetrieval(), 3);
    }

    @Test
    void shouldUseDdlMemoryFallbackWhenSopConfidenceIsLow() {
        String question = "ssis过去一小时有告警 这是为什么";
        NamespaceQueryEnhancer.QueryEnhancement enhancement = new NamespaceQueryEnhancer.QueryEnhancement(
                question,
                question,
                List.of(),
                List.of(),
                "fallback"
        );

        when(namespaceDdlCatalog.resolve("ssis"))
                .thenReturn(new NamespaceDdlCatalog.NamespaceSelection("ssis", "SSISDB", List.of("SSISIR_ErrorSummary")));
        when(namespaceDdlCatalog.resolveRoutingWeights("ssis"))
                .thenReturn(new NamespaceDdlCatalog.RoutingWeights(0.55d, 0.30d, 0.15d));
        when(databaseContextHolder.getCurrentDatabase()).thenReturn("SSISDB");

        when(ssisEnhancer.supports("ssis")).thenReturn(true);
        when(ssisEnhancer.enhance("ssis", question)).thenReturn(enhancement);

        when(promptTemplateService.loadNamespaceSystemPrompt("ssis")).thenReturn("namespace-system-rules");
        when(promptTemplateService.loadPrompt("sql-generation.txt")).thenReturn(
                "{{namespace_system_prompt}}\n{{schema}}\n{{question_sql_examples_section}}\n{{sop_context}}\nQ:{{question}}\n{{retry_context}}"
        );
        when(databaseMetadataService.getSchema()).thenReturn("Table: SSISIR_ErrorSummary\nColumns:\n- ErrorCode (nvarchar)");
        when(sopRetrievalService.retrieveRelevantDatabaseSop("ssis", question, 3))
                .thenReturn(new SopRetrievalResult("- no SOP found for this database", 0.01d, 1, 1, 0, ""));
        when(questionSqlMemoryService.retrieveExamples(question, 2))
                .thenReturn(new QuestionSqlMemoryService.ExampleRetrievalResult("1. Question: yesterday same alert\n   SQL: select * from SSISIR_ErrorSummary", 1, 0.55d));
        when(promptTraceStore.savePromptTrace(anyString(), anyString(), anyDouble(), anyDouble(), anyDouble(), anyString(), anyBoolean(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("trace-2");
        when(llmGateway.generate(anyString())).thenReturn("select top 10 * from SSISIR_ErrorSummary");

        orchestrator.setActiveDatabase("ssis");
        String sql = orchestrator.generateSql(question);

        assertEquals("select top 10 * from SSISIR_ErrorSummary", sql);

        ArgumentCaptor<String> routeCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> useMemoryCaptor = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);

        verify(promptTraceStore).savePromptTrace(
                eq(question),
                eq("SSISDB"),
                anyDouble(),
                anyDouble(),
                anyDouble(),
                routeCaptor.capture(),
                useMemoryCaptor.capture(),
                promptCaptor.capture(),
                anyString(),
                anyString(),
                anyString(),
                anyString()
        );

        assertEquals("DDL_MEMORY_FALLBACK", routeCaptor.getValue());
        assertTrue(useMemoryCaptor.getValue());
        assertTrue(promptCaptor.getValue().contains("Table: SSISIR_ErrorSummary"));
        assertTrue(promptCaptor.getValue().contains("Question-SQL Examples:"));
    }
}
