package org.sqlagent.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import org.sqlagent.config.DatabaseContextHolder;
import org.sqlagent.dto.QueryRequest;
import org.sqlagent.dto.QueryResponse;
import org.sqlagent.service.EmbeddingService;
import org.sqlagent.service.OllamaAiService;

import java.util.List;
import java.util.Map;

@RestController
@Slf4j
public class QueryController {

    private final OllamaAiService ollamaAiService;
    private final EmbeddingService embeddingService;
    private final DatabaseContextHolder databaseContextHolder;

    public QueryController(
            OllamaAiService ollamaAiService,
            EmbeddingService embeddingService,
            DatabaseContextHolder databaseContextHolder) {
        this.ollamaAiService = ollamaAiService;
        this.embeddingService = embeddingService;
        this.databaseContextHolder = databaseContextHolder;
    }

    /**
     * 推荐问题接口：用于 UI 左侧“换一批”与示例问题列表。
     * 这里不做数据库上下文切换，纯粹返回示例问题。
     */
    @GetMapping("/api/examples")
    public List<String> examples(@RequestParam(value = "refresh", required = false, defaultValue = "false") boolean refresh) {
        return ollamaAiService.generateExamples();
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
        try {
            String question = request.getQuestion();
            String database = request.getDatabase();

            if (database != null && !database.isBlank()) {
                String normalizedDatabase = database.trim();
                String currentDatabase = databaseContextHolder.getCurrentDatabase();
                boolean switched = currentDatabase == null || !currentDatabase.equalsIgnoreCase(normalizedDatabase);
                ollamaAiService.setActiveDatabase(database);
                if (switched) {
                    embeddingService.initializeSchemaCollection();
                    log.info("请求数据库切换: database={}", normalizedDatabase);
                }
            }

            Map<String, Object> queryResult = ollamaAiService.queryWithRetry(question);
            String sql = (String) queryResult.getOrDefault("sql", "");
            List<Map<String, Object>> data = (List<Map<String, Object>>) queryResult.get("data");
            response.setStatus((String) queryResult.getOrDefault("status", "success"));
            response.setSql(sql);
            response.setData(data);
            response.setClarificationQuestion((String) queryResult.get("clarificationQuestion"));
            response.setLastAttemptSql((String) queryResult.get("lastAttemptSql"));
            response.setLastAttemptError((String) queryResult.get("lastAttemptError"));

            if ("needs_clarification".equals(response.getStatus())) {
                response.setAnswer(response.getClarificationQuestion());
                response.setSql(response.getLastAttemptSql() != null ? response.getLastAttemptSql() : sql);
                return response;
            }

            String answer = ollamaAiService.generateAnswer(question, data);
            response.setAnswer(answer);

        } catch (Exception e) {
            response.setAnswer("查询失败");
            response.setError(e.getMessage());
            response.setStatus("error");
            e.printStackTrace();
        }

        return response;
    }

}