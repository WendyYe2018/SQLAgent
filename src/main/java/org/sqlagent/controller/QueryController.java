package org.sqlagent.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import org.sqlagent.application.query.QueryOrchestrator;
import org.sqlagent.infrastructure.memory.ConversationMemoryService;
import org.sqlagent.dto.PromptFeedbackRequest;
import org.sqlagent.dto.QueryRequest;
import org.sqlagent.dto.QueryResponse;
import org.sqlagent.infrastructure.trace.PromptTraceStore;

import java.util.List;
import java.util.HashMap;
import java.util.Map;

@RestController
@Slf4j
public class QueryController {

    private final QueryOrchestrator queryOrchestrator;
    private final ConversationMemoryService conversationMemoryService;

    public QueryController(QueryOrchestrator queryOrchestrator, ConversationMemoryService conversationMemoryService) {
        this.queryOrchestrator = queryOrchestrator;
        this.conversationMemoryService = conversationMemoryService;
    }

    /**
     * 统一查询入口：POST /api/query
     *
     * 设计说明：
     * 1) 前端显式传 database；
     * 2) 服务端按本次请求切到该 database 执行；
     * 3) 不在 finally 里恢复旧库，否则会在真正查询前把上下文又改回去，导致 taobao/ssis 混用。
     */
    @PostMapping("/api/query")
    public QueryResponse query(@RequestBody QueryRequest request) {

        QueryResponse response = new QueryResponse();
        String question = request.getQuestion();
        String database = request.getDatabase();
        String normalizedDatabase = normalizeDatabase(database);
        String sessionId = conversationMemoryService.normalizeSessionId(request.getSessionId());
        response.setSessionId(sessionId);
        try {
            // 2) namespace 配置驱动切库（database + DDL table 列表）
            queryOrchestrator.setActiveDatabase(normalizedDatabase);
            log.info("请求数据库切换: database={}", normalizedDatabase);

            // 3) 统一走“生成 SQL -> 校验 -> 执行 -> 失败重试”的主链路
            String conversationContext = conversationMemoryService.buildContext(normalizedDatabase, sessionId);
            Map<String, Object> queryResult = queryOrchestrator.queryWithRetry(question, conversationContext);
            String sql = (String) queryResult.getOrDefault("sql", "");
            List<Map<String, Object>> data = (List<Map<String, Object>>) queryResult.get("data");
            response.setStatus((String) queryResult.getOrDefault("status", "success"));
            response.setSql(sql);
            response.setData(data);
            response.setClarificationQuestion((String) queryResult.get("clarificationQuestion"));
            response.setLastAttemptSql((String) queryResult.get("lastAttemptSql"));
            response.setLastAttemptError((String) queryResult.get("lastAttemptError"));
            response.setPromptTraceId((String) queryResult.get("promptTraceId"));

            // 4) 如果多次失败仍无法确定语义，直接返回澄清问题给前端
            if ("needs_clarification".equals(response.getStatus())) {
                response.setAnswer(response.getClarificationQuestion());
                response.setSql(response.getLastAttemptSql() != null ? response.getLastAttemptSql() : sql);
                conversationMemoryService.appendTurn(
                        normalizedDatabase,
                        sessionId,
                        question,
                        response.getAnswer(),
                        response.getSql()
                );
                return response;
            }

            // 5) SQL 执行成功后再生成自然语言回答
            String answer = queryOrchestrator.generateAnswer(question, data);
            response.setAnswer(answer);
            conversationMemoryService.appendTurn(
                    normalizedDatabase,
                    sessionId,
                    question,
                    answer,
                    sql
            );

        } catch (Exception e) {
            // 统一兜底错误响应，避免前端拿到 500 页面
            response.setAnswer("查询失败");
            response.setError(e.getMessage());
            response.setStatus("error");
            conversationMemoryService.appendTurn(
                    normalizedDatabase,
                    sessionId,
                    question,
                    response.getAnswer() + "：" + e.getMessage(),
                    response.getSql()
            );
            e.printStackTrace();
        }

        return response;
    }

    @PostMapping("/api/query/prompt-feedback")
    public Map<String, Object> promptFeedback(@RequestBody PromptFeedbackRequest request) {
        Map<String, Object> result = new HashMap<>();
        try {
            String database = request.getDatabase();
            if (database != null && !database.isBlank()) {
                queryOrchestrator.setActiveDatabase(database);
            }
            boolean updated = queryOrchestrator.submitPromptFeedback(
                    request.getTraceId(),
                    request.getScore(),
                    request.getComment()
            );
            boolean savedToMemory = false;
            Integer score = request.getScore();
            if (updated && score != null && score >= 4) {
                PromptTraceStore.TraceRecord traceRecord = queryOrchestrator.findPromptTraceRecord(request.getTraceId());
                if (traceRecord != null) {
                    String question = traceRecord.question();
                    String generatedSql = traceRecord.generatedSql();
                    boolean executionSuccess = "success".equalsIgnoreCase(traceRecord.executionStatus());
                    if (executionSuccess && question != null && !question.isBlank() && generatedSql != null && !generatedSql.isBlank()) {
                        queryOrchestrator.rememberLikedSql(question, generatedSql);
                        savedToMemory = true;
                    } else if (!executionSuccess) {
                        log.info("跳过 Question-SQL 入库：traceId={}，executionStatus={}", request.getTraceId(), traceRecord.executionStatus());
                    }
                }
            }
            result.put("status", updated ? "success" : "not_found");
            result.put("updated", updated);
            result.put("savedToMemory", savedToMemory);
            return result;
        } catch (Exception e) {
            result.put("status", "error");
            result.put("updated", false);
            result.put("savedToMemory", false);
            result.put("error", e.getMessage());
            return result;
        }
    }

    private String normalizeDatabase(String database) {
        if (database == null || database.isBlank()) {
            return "";
        }
        return database.trim().toLowerCase();
    }

}