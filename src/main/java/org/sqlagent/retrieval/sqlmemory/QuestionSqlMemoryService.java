package org.sqlagent.retrieval.sqlmemory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.sqlagent.storage.sqlmemory.QuestionSqlVectorStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class QuestionSqlMemoryService {

    private static final Logger log = LoggerFactory.getLogger(QuestionSqlMemoryService.class);

    private final QuestionSqlVectorStore questionSqlVectorStore;

    public QuestionSqlMemoryService(QuestionSqlVectorStore questionSqlVectorStore) {
        this.questionSqlVectorStore = questionSqlVectorStore;
    }

    /**
     * 将历史 question-sql 记忆格式化到 prompt 中，帮助模型复用已验证过的查询模式。
     */
    public String buildExamplesBlock(String question, int limit) {
        return retrieveExamples(question, limit).block();
    }

    public ExampleRetrievalResult retrieveExamples(String question, int limit) {
        List<Map<String, String>> examples = questionSqlVectorStore.searchSimilarQuestionSql(question, limit);
        log.info("Question-SQL 召回：question={}，requestLimit={}，retrieved={}",
                preview(question, 120), limit, examples.size());
        if (examples.isEmpty()) {
            return new ExampleRetrievalResult("- no similar question-sql examples", 0, 0d);
        }

        List<String> lines = new ArrayList<>();
        int index = 1;
        for (Map<String, String> example : examples) {
            String q = example.getOrDefault("question", "").trim();
            String sql = example.getOrDefault("sql", "").trim();
            if (q.isBlank() || sql.isBlank()) {
                continue;
            }
            lines.add(index + ". Question: " + q);
            lines.add("   SQL: " + sql);
            index++;
        }
        int formattedCount = Math.max(0, index - 1);
        log.debug("Question-SQL 召回格式化后条数：{}", formattedCount);
        if (lines.isEmpty()) {
            return new ExampleRetrievalResult("- no similar question-sql examples", 0, 0d);
        }
        return new ExampleRetrievalResult(String.join("\n", lines), formattedCount, estimateConfidence(formattedCount));
    }

    /**
     * 查询成功后写入记忆库（Qdrant 可用时持久化，不可用时本地降级）。
     */
    public void remember(String question, String sql) {
        if (question == null || question.isBlank() || sql == null || sql.isBlank()) {
            return;
        }
        log.info("写入 Question-SQL 记忆：question={}，sql={}", preview(question, 120), preview(sql, 240));
        questionSqlVectorStore.addQuestionSqlMemory(question, sql);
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

    private double estimateConfidence(int count) {
        if (count <= 0) {
            return 0d;
        }
        if (count == 1) {
            return 0.55d;
        }
        if (count == 2) {
            return 0.72d;
        }
        return 0.82d;
    }

    public record ExampleRetrievalResult(
            String block,
            int count,
            double confidence) {}
}
