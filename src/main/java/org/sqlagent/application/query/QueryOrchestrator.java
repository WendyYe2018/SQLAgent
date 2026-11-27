package org.sqlagent.application.query;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.sqlagent.retrieval.sqlmemory.QuestionSqlMemoryService;
import org.sqlagent.db.DatabaseContextHolder;
import org.sqlagent.db.SqlExecutor;
import org.sqlagent.service.LlmGateway;
import org.sqlagent.storage.sqlmemory.QuestionSqlVectorStore;
import org.sqlagent.retrieval.prompt.PromptContextAssembler;
import org.sqlagent.retrieval.prompt.PromptTemplateService;
import org.sqlagent.retrieval.sop.SopRetrievalService;
import org.sqlagent.storage.metadata.DatabaseMetadataService;
import org.sqlagent.db.SqlCleaner;
import org.sqlagent.db.SqlValidator;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class QueryOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(QueryOrchestrator.class);

    @Value("${ollama.prompt-max-tokens:12000}")
    private int promptMaxTokens;

    @Value("${app.logging.full-prompt:true}")
    private boolean fullPromptLoggingEnabled;

    private final DatabaseMetadataService databaseMetadataService;
    private final PromptTemplateService promptTemplateService;
    private final SqlExecutor sqlExecutor;
    private final PromptContextAssembler promptContextAssembler;
    private final QuestionSqlVectorStore questionSqlVectorStore;
    private final SopRetrievalService sopRetrievalService;
    private final DatabaseContextHolder databaseContextHolder;
    private final QuestionSqlMemoryService questionSqlMemoryService;
    private final LlmGateway llmGateway;

    public QueryOrchestrator(
            DatabaseMetadataService databaseMetadataService,
            PromptTemplateService promptTemplateService,
            SqlExecutor sqlExecutor,
            PromptContextAssembler promptContextAssembler,
            QuestionSqlVectorStore questionSqlVectorStore,
            SopRetrievalService sopRetrievalService,
            DatabaseContextHolder databaseContextHolder,
            QuestionSqlMemoryService questionSqlMemoryService,
            LlmGateway llmGateway) {
        this.databaseMetadataService = databaseMetadataService;
        this.promptTemplateService = promptTemplateService;
        this.sqlExecutor = sqlExecutor;
        this.promptContextAssembler = promptContextAssembler;
        this.questionSqlVectorStore = questionSqlVectorStore;
        this.sopRetrievalService = sopRetrievalService;
        this.databaseContextHolder = databaseContextHolder;
        this.questionSqlMemoryService = questionSqlMemoryService;
        this.llmGateway = llmGateway;
    }

    public void setActiveDatabase(String database) {
        if (database != null && !database.isBlank()) {
            // 请求级切库：SQL 执行、schema 读取、向量集合都跟随本次 database
            databaseContextHolder.setCurrentDatabase(database);
            questionSqlVectorStore.setDatabaseName(database);
            databaseMetadataService.setActiveDatabaseName(database);
            log.info("已切换 activeDatabase={}，collection={}，schema cache will refresh on next call", database, database);
        }
    }

    public String generateSql(String question) {
        return generateSql(question, null, null);
    }

    public String generateSql(String question, String lastSql, String lastError) {
        return generateSql(question, lastSql, lastError, "");
    }

    private String generateSql(String question, String lastSql, String lastError, String introspectionContext) {
        log.info("开始生成 SQL：question={}，retryContext={}，introspectionContext={}",
                preview(question, 120),
                lastSql != null && !lastSql.isBlank(),
                introspectionContext != null && !introspectionContext.isBlank());
        String prompt = buildSqlPrompt(question, lastSql, lastError, introspectionContext);
        log.debug("SQL 生成 Prompt 预览：{}", preview(prompt, 1200));
        if (fullPromptLoggingEnabled) {
            log.info("SQL 生成完整 Prompt 开始 >>>\n{}\n<<< SQL 生成完整 Prompt 结束", prompt);
        }
        try {
            return llmGateway.generate(prompt);
        } catch (Exception e) {
            log.error("生成 SQL 失败，question={}", question, e);
            throw e;
        }
    }

    public Map<String, Object> queryWithRetry(String question) {
        String sql = null;
        String lastError = null;

        // 外层重试：针对 SQL 生成或执行失败进行最多 3 次修复尝试
        for (int i = 0; i < 3; i++) {
            try {
                log.info("进入 SQL 重试轮次：attempt={}，question={}", i + 1, preview(question, 120));
                String introspectionContext = "";
                String llmResponse = null;
                // 内层中间 SQL：最多 2 轮“先探测再生成最终 SQL”
                for (int j = 0; j < 2; j++) {
                    llmResponse = generateSql(question, sql, lastError, introspectionContext);
                    if (!containsIntermediateSqlMarker(llmResponse)) {
                        break;
                    }
                    log.info("触发 intermediate_sql：attempt={}，round={}，responsePreview={}",
                            i + 1, j + 1, preview(llmResponse, 300));
                    String intermediateSql = SqlCleaner.extractSql(llmResponse);
                    SqlValidator.validate(intermediateSql);
                    List<Map<String, Object>> intermediateRows = sqlExecutor.execute(intermediateSql);
                    log.info("中间 SQL 执行完成：sql={}，rows(top20)={}",
                            preview(intermediateSql, 300), Math.min(intermediateRows.size(), 20));
                    introspectionContext = "Intermediate SQL:\n" + intermediateSql + "\n\nIntermediate Result (top 20):\n"
                            + intermediateRows.stream().limit(20).toList();
                }

                sql = SqlCleaner.clean(llmResponse);
                log.info("最终 SQL 候选：{}", preview(sql, 400));
                SqlValidator.validate(sql);
                List<Map<String, Object>> data = sqlExecutor.execute(sql);
                log.info("最终 SQL 执行成功：rows={}", data.size());

                // 只记录“最终成功执行”的 SQL；失败 SQL 与 intermediate_sql 均不写入记忆库。
                questionSqlMemoryService.remember(question, sql);

                Map<String, Object> result = new HashMap<>();
                result.put("status", "success");
                result.put("sql", sql);
                result.put("data", data);
                return result;
            } catch (Exception e) {
                lastError = e.getMessage();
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
        return result;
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

    private String buildSqlPrompt(String question, String lastSql, String lastError, String introspectionContext) {
        // 重试上下文：把上一轮失败信息喂给模型，减少重复犯错
        String retryContext = (lastSql == null || lastError == null)
                ? ""
                : "Previous SQL:\n" + lastSql + "\n\nPrevious error:\n" + lastError;

        // 提示词由三块组成：schema、sample rows、历史问答 SQL 示例
        String relevantSchema = promptContextAssembler.buildSchemaContext(question);
        String sampleRowsContext = promptContextAssembler.buildSampleRowsContext(relevantSchema);
        String examplesContext = questionSqlMemoryService.buildExamplesBlock(question, 3);
        // SOP 采用“先召回再注入”：按问题相关性只注入 top3 文件，避免把全部 SOP 灌入上下文
        String sopContext = sopRetrievalService.loadRelevantDatabaseSop(
                databaseContextHolder.getCurrentDatabase(),
                question,
                3
        );
        PromptContextAssembler.PromptSlices slices = promptContextAssembler.fitPromptBudget(
                relevantSchema,
                sampleRowsContext,
                examplesContext,
                sopContext,
                promptMaxTokens
        );

        String prompt = promptTemplateService.loadPrompt("sql-generation.txt");
        String finalPrompt = prompt
                .replace("{{schema}}", slices.schemaContext())
                .replace("{{sample_rows}}", slices.sampleRowsContext())
                .replace("{{question_sql_examples}}", slices.examplesContext())
                .replace("{{sop_context}}", slices.sopContext())
                .replace("{{question}}", question)
                .replace("{{retry_context}}", retryContext)
                .replace("{{introspection_context}}", introspectionContext == null ? "" : introspectionContext);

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
        return finalPrompt;
    }

    private boolean containsIntermediateSqlMarker(String llmResponse) {
        if (llmResponse == null || llmResponse.isBlank()) {
            return false;
        }
        String normalized = llmResponse.toLowerCase();
        return normalized.contains("intermediate_sql");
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
}
