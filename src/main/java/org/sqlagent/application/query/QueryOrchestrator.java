package org.sqlagent.application.query;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.sqlagent.config.NamespaceDdlCatalog;
import org.sqlagent.retrieval.enhancer.NamespaceQueryEnhancer;
import org.sqlagent.retrieval.sqlmemory.QuestionSqlMemoryService;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;
import org.sqlagent.db.SqlExecutor;
import org.sqlagent.infrastructure.ai.LlmGateway;
import org.sqlagent.storage.sqlmemory.QuestionSqlVectorStore;
import org.sqlagent.retrieval.prompt.PromptContextAssembler;
import org.sqlagent.retrieval.prompt.PromptTemplateService;
import org.sqlagent.retrieval.prompt.PromptRoutingService;
import org.sqlagent.retrieval.sop.SopRetrievalService;
import org.sqlagent.retrieval.sop.SopRetrievalResult;
import org.sqlagent.infrastructure.trace.PromptTraceStore;
import org.sqlagent.storage.metadata.DatabaseMetadataService;
import org.sqlagent.db.SqlCleaner;
import org.sqlagent.db.SqlValidator;

import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class QueryOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(QueryOrchestrator.class);
    private static final DateTimeFormatter TRACE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    @Value("${ollama.prompt-max-tokens:12000}")
    private int promptMaxTokens;

    @Value("${app.logging.full-prompt:true}")
    private boolean fullPromptLoggingEnabled;

    private final DatabaseMetadataService databaseMetadataService;
    private final PromptTemplateService promptTemplateService;
    private final SqlExecutor sqlExecutor;
    private final PromptContextAssembler promptContextAssembler;
    private final PromptRoutingService promptRoutingService;
    private final QuestionSqlVectorStore questionSqlVectorStore;
    private final SopRetrievalService sopRetrievalService;
    private final DatabaseContextHolder databaseContextHolder;
    private final QuestionSqlMemoryService questionSqlMemoryService;
    private final PromptTraceStore promptTraceStore;
    private final LlmGateway llmGateway;
    private final NamespaceDdlCatalog namespaceDdlCatalog;
    private final List<NamespaceQueryEnhancer> queryEnhancers;
    private volatile String activeNamespace = "default";

    public QueryOrchestrator(
            DatabaseMetadataService databaseMetadataService,
            PromptTemplateService promptTemplateService,
            SqlExecutor sqlExecutor,
            PromptContextAssembler promptContextAssembler,
            PromptRoutingService promptRoutingService,
            QuestionSqlVectorStore questionSqlVectorStore,
            SopRetrievalService sopRetrievalService,
            DatabaseContextHolder databaseContextHolder,
            QuestionSqlMemoryService questionSqlMemoryService,
            PromptTraceStore promptTraceStore,
            LlmGateway llmGateway,
            NamespaceDdlCatalog namespaceDdlCatalog,
            List<NamespaceQueryEnhancer> queryEnhancers) {
        this.databaseMetadataService = databaseMetadataService;
        this.promptTemplateService = promptTemplateService;
        this.sqlExecutor = sqlExecutor;
        this.promptContextAssembler = promptContextAssembler;
        this.promptRoutingService = promptRoutingService;
        this.questionSqlVectorStore = questionSqlVectorStore;
        this.sopRetrievalService = sopRetrievalService;
        this.databaseContextHolder = databaseContextHolder;
        this.questionSqlMemoryService = questionSqlMemoryService;
        this.promptTraceStore = promptTraceStore;
        this.llmGateway = llmGateway;
        this.namespaceDdlCatalog = namespaceDdlCatalog;
        this.queryEnhancers = queryEnhancers;
    }

    public void setActiveDatabase(String namespaceOrDatabase) {
        NamespaceDdlCatalog.NamespaceSelection selection = namespaceDdlCatalog.resolve(namespaceOrDatabase);
        activeNamespace = selection.namespace();
        databaseContextHolder.setCurrentDatabase(selection.database());
        // question-sql 记忆仍按 namespace 维度，不与 DDL 表清单耦合
        questionSqlVectorStore.setDatabaseName(activeNamespace);
        databaseMetadataService.setActiveContext(activeNamespace, selection.database());
        log.info("已切换 namespace={}，activeDatabase={}，ddlTables={}",
                activeNamespace, selection.database(), selection.tables().size());
    }

    public String generateSql(String question) {
        return generateSqlWithTrace(question, "", null, null).sql();
    }

    public String generateSql(String question, String lastSql, String lastError) {
        return generateSqlWithTrace(question, "", lastSql, lastError).sql();
    }

    private SqlGenerationResult generateSqlWithTrace(String question, String conversationContext, String lastSql, String lastError) {
        log.info("开始生成 SQL：question={}，retryContext={}",
                preview(question, 120),
                lastSql != null && !lastSql.isBlank());
        PromptBuildResult promptBuildResult = buildSqlPrompt(question, conversationContext, lastSql, lastError);
        String prompt = promptBuildResult.prompt();
        log.debug("SQL 生成 Prompt 预览：{}", preview(prompt, 1200));
        if (fullPromptLoggingEnabled) {
            log.info("SQL 生成完整 Prompt 开始 >>>\n{}\n<<< SQL 生成完整 Prompt 结束", prompt);
        }
        try {
            String sql = llmGateway.generate(prompt);
            return new SqlGenerationResult(sql, promptBuildResult.traceId());
        } catch (Exception e) {
            log.error("生成 SQL 失败，question={}", question, e);
            throw e;
        }
    }

    public Map<String, Object> queryWithRetry(String question) {
        return queryWithRetry(question, "");
    }

    public Map<String, Object> queryWithRetry(String question, String conversationContext) {
        String sql = null;
        String lastError = null;
        String promptTraceId = null;

        // 外层重试：针对 SQL 生成或执行失败进行最多 3 次修复尝试
        for (int i = 0; i < 3; i++) {
            try {
                log.info("进入 SQL 重试轮次：attempt={}，question={}", i + 1, preview(question, 120));
                SqlGenerationResult generation = generateSqlWithTrace(question, conversationContext, sql, lastError);
                String llmResponse = generation.sql();
                promptTraceId = generation.traceId();

                sql = SqlCleaner.clean(llmResponse);
                log.info("最终 SQL 候选：{}", preview(sql, 400));
                SqlValidator.validate(sql);
                List<Map<String, Object>> data = sqlExecutor.execute(sql);
                log.info("最终 SQL 执行成功：rows={}", data.size());
                promptTraceStore.updateExecutionResult(promptTraceId, sql, "success", "");

                Map<String, Object> result = new HashMap<>();
                result.put("status", "success");
                result.put("sql", sql);
                result.put("data", data);
                result.put("promptTraceId", promptTraceId);
                return result;
            } catch (Exception e) {
                lastError = e.getMessage();
                promptTraceStore.updateExecutionResult(promptTraceId, sql, "retry_failed", lastError);
                log.warn("SQL 执行失败，重试第 {} 次，question={}，sql={}，error={}", i + 1, question, sql, lastError);
            }
        }

        String finalMessage = "我已经尝试了 3 次 SQL，但仍无法确定业务语义。请确认你要统计的定义，例如“已发货”还是“已完成”，以及对应字段名是什么。";

        Map<String, Object> result = new HashMap<>();
        result.put("status", "needs_clarification");
        result.put("sql", sql);
        result.put("data", List.of());
        result.put("lastAttemptSql", sql);
        result.put("lastAttemptError", lastError);
        result.put("clarificationQuestion", finalMessage);
        result.put("promptTraceId", promptTraceId);
        promptTraceStore.updateExecutionResult(promptTraceId, sql, "needs_clarification", lastError);
        return result;
    }

    public void rememberLikedSql(String question, String sql) {
        questionSqlMemoryService.remember(question, sql);
    }

    public boolean submitPromptFeedback(String traceId, Integer score, String comment) {
        Integer normalizedScore = score;
        if (normalizedScore != null) {
            if (normalizedScore < 1) {
                normalizedScore = 1;
            } else if (normalizedScore > 5) {
                normalizedScore = 5;
            }
        }
        return promptTraceStore.submitCustomerFeedback(traceId, normalizedScore, comment);
    }

    public PromptTraceStore.TraceRecord findPromptTraceRecord(String traceId) {
        return promptTraceStore.findTraceRecord(traceId);
    }

    public String generateAnswer(String question, Object result) throws IOException {
        String prompt = promptTemplateService.loadPrompt("answer-generation.txt");
        prompt = prompt
                .replace("{{question}}", question)
                .replace("{{result}}", result.toString());
        try {
            return llmGateway.generate(prompt);
        } catch (Exception e) {
            log.error("生成回答失败，question={}, result={}", question, result, e);
            throw e;
        }
    }

    private PromptBuildResult buildSqlPrompt(String question, String conversationContext, String lastSql, String lastError) {
        // 重试上下文：把上一轮失败信息喂给模型，减少重复犯错
        String retryContext = (lastSql == null || lastError == null)
                ? ""
                : "Previous SQL:\n" + lastSql + "\n\nPrevious error:\n" + lastError;

        NamespaceQueryEnhancer.QueryEnhancement enhancement = enhanceForNamespace(activeNamespace, question);
        String questionForSopRetrieval = enhancement.questionForSopRetrieval();

        // 各 service 只返回各自字符串，这里统一组装 prompt 输入
        String namespaceSystemPrompt = promptTemplateService.loadNamespaceSystemPrompt(activeNamespace);
        String relevantSchema = databaseMetadataService.getSchema();
        SopRetrievalResult sopRetrieval = sopRetrievalService.retrieveRelevantDatabaseSop(
                activeNamespace,
                questionForSopRetrieval,
                3
        );
        QuestionSqlMemoryService.ExampleRetrievalResult examples = questionSqlMemoryService.retrieveExamples(
                enhancement.normalizedQuestion(),
                2
        );
        double metadataScore = estimateMetadataConfidence(relevantSchema);
        NamespaceDdlCatalog.RoutingWeights routingWeights = namespaceDdlCatalog.resolveRoutingWeights(activeNamespace);
        PromptRoutingService.PromptRoutingDecision decision = promptRoutingService.decide(
                activeNamespace,
                sopRetrieval.confidence(),
                metadataScore,
                examples.confidence(),
                routingWeights
        );
        boolean sopFirst = decision.route() == PromptRoutingService.PromptRoute.SOP_FIRST;
        String sopContext = sopFirst ? sopRetrieval.context() : "";
        String sampleRowsForPrompt = "";
        String examplesContext = decision.useMemoryExamples() ? examples.block() : "";
        String examplesSection = decision.useMemoryExamples()
                ? "Question-SQL Examples:\n\n" + examplesContext + "\n"
                : "";

        PromptContextAssembler.PromptBudgetRatios ratios = budgetByRoute(decision.route());
        log.info("查询预处理完成：namespace={}，normalizedQuestion={}，timestamps={}，enhanceReason={}，extraKeywords={}",
                activeNamespace,
                preview(enhancement.normalizedQuestion(), 120),
                enhancement.timestamps() == null ? 0 : enhancement.timestamps().size(),
                enhancement.reason(),
                String.join(",", enhancement.extraKeywords()));
        log.info("Prompt 原始上下文：namespacePromptChars={}，schemaChars={}，sampleChars={}，exampleChars={}，sopChars={}",
                namespaceSystemPrompt == null ? 0 : namespaceSystemPrompt.length(),
                relevantSchema == null ? 0 : relevantSchema.length(),
                0,
                examplesContext == null ? 0 : examplesContext.length(),
                sopContext == null ? 0 : sopContext.length());
        log.info("Prompt 路由决策：route={}，reason={}，weights=[sop={},ddl={},example={}]，sopScore={}，metadataScore={}，memoryScore={}，useMemory={}",
                decision.route(),
                decision.reason(),
                routingWeights.sopWeight(),
                routingWeights.ddlWeight(),
                routingWeights.exampleWeight(),
                decision.sopScore(),
                decision.metadataScore(),
                decision.memoryScore(),
                decision.useMemoryExamples());

        PromptContextAssembler.PromptSlices slices = promptContextAssembler.fitPromptBudget(
                relevantSchema,
                sampleRowsForPrompt,
                examplesContext,
                sopContext,
                promptMaxTokens,
                ratios
        );

        String prompt = promptTemplateService.loadPrompt("sql-generation.txt");
        String finalPrompt = prompt
                .replace("{{namespace_system_prompt}}", namespaceSystemPrompt == null ? "" : namespaceSystemPrompt)
                .replace("{{schema}}", slices.schemaContext())
                .replace("{{sample_rows}}", slices.sampleRowsContext())
                .replace("{{question_sql_examples_section}}", examplesSection)
                .replace("{{sop_context}}", slices.sopContext())
                .replace("{{conversation_context}}", conversationContext == null ? "" : conversationContext)
                .replace("{{question}}", question)
                .replace("{{retry_context}}", retryContext);

        String traceId = promptTraceStore.savePromptTrace(
                question,
                databaseContextHolder.getCurrentDatabase(),
                decision.sopScore(),
                decision.metadataScore(),
                decision.memoryScore(),
                decision.route().name(),
                decision.useMemoryExamples(),
                finalPrompt,
                sopRetrieval.selectedFileNames(),
                enhancement.reason(),
                questionForSopRetrieval,
                formatTimestamps(enhancement.timestamps())
        );

        log.info("Prompt 组装完成：schemaChars={}，sampleChars={}，exampleChars={}，sopChars={}，finalChars={}，maxTokens={}",
                slices.schemaContext().length(),
                slices.sampleRowsContext().length(),
                slices.examplesContext().length(),
                slices.sopContext().length(),
                finalPrompt.length(),
                promptMaxTokens);
        log.debug("Schema 预览：{}", preview(slices.schemaContext(), 400));
        log.debug("Sample rows 预览：{}", preview(slices.sampleRowsContext(), 400));
        log.debug("Question-SQL 示例预览：{}", preview(slices.examplesContext(), 400));
        log.debug("SOP 预览：{}", preview(slices.sopContext(), 400));
        log.info("Prompt trace 已记录：traceId={}", traceId);
        return new PromptBuildResult(finalPrompt, traceId);
    }

    private String preview(String text, int maxLength) {
        if (text == null) {
            return "null";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...(truncated)";
    }

    private double estimateMetadataConfidence(String schemaContext) {
        boolean hasSchema = schemaContext != null && !schemaContext.isBlank() && !"- empty schema context".equals(schemaContext);
        if (!hasSchema) {
            return 0d;
        }
        return 0.8d;
    }

    private PromptContextAssembler.PromptBudgetRatios budgetByRoute(PromptRoutingService.PromptRoute route) {
        if (route == PromptRoutingService.PromptRoute.SOP_FIRST) {
            return new PromptContextAssembler.PromptBudgetRatios(0.30, 0.15, 0.10, 0.45);
        }
        return new PromptContextAssembler.PromptBudgetRatios(0.60, 0.05, 0.35, 0.00);
    }

    private NamespaceQueryEnhancer.QueryEnhancement enhanceForNamespace(String namespace, String question) {
        if (queryEnhancers != null) {
            for (NamespaceQueryEnhancer enhancer : queryEnhancers) {
                if (enhancer != null && enhancer.supports(namespace)) {
                    return enhancer.enhance(namespace, question);
                }
            }
        }
        String normalized = question == null ? "" : question.replaceAll("\\s+", " ").trim();
        return new NamespaceQueryEnhancer.QueryEnhancement(
                normalized,
                normalized,
                List.of(),
                List.of(),
                "fallback_no_enhancer"
        );
    }

    private record PromptBuildResult(String prompt, String traceId) {}

    private record SqlGenerationResult(String sql, String traceId) {}

    private String formatTimestamps(List<java.time.LocalDateTime> timestamps) {
        if (timestamps == null || timestamps.isEmpty()) {
            return "";
        }
        return timestamps.stream()
                .map(time -> time == null ? "" : TRACE_TIME_FORMATTER.format(time))
                .filter(text -> !text.isBlank())
                .collect(Collectors.joining(","));
    }
}
