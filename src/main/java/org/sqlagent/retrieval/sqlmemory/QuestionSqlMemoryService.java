package org.sqlagent.retrieval.sqlmemory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.sqlagent.storage.sqlmemory.QuestionSqlVectorStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class QuestionSqlMemoryService {

    private static final Logger log = LoggerFactory.getLogger(QuestionSqlMemoryService.class);
    private static final Pattern SQL_LIKE_PREFIX = Pattern.compile("^\\s*(with|select|insert|update|delete|merge|create|alter|drop|truncate)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SQL_TOKEN_PATTERN = Pattern.compile("\\b(select|from|where|join|group\\s+by|order\\s+by|having|union|with|on|count\\s*\\()\\b", Pattern.CASE_INSENSITIVE);

    private final QuestionSqlVectorStore questionSqlVectorStore;

    public QuestionSqlMemoryService(QuestionSqlVectorStore questionSqlVectorStore) {
        this.questionSqlVectorStore = questionSqlVectorStore;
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
        String normalizedQuestion = question.trim();
        String normalizedSql = sql.trim();
        if (looksLikeSqlQuestion(normalizedQuestion)) {
            log.info("跳过 Question-SQL 入库：问题疑似 SQL 原文，question={}", preview(normalizedQuestion, 120));
            return;
        }
        if (!isHighValueSql(normalizedSql)) {
            log.info("跳过 Question-SQL 入库：SQL 复杂度不足，sql={}", preview(normalizedSql, 240));
            return;
        }
        log.info("写入 Question-SQL 记忆：question={}，sql={}", preview(normalizedQuestion, 120), preview(normalizedSql, 240));
        questionSqlVectorStore.addQuestionSqlMemory(normalizedQuestion, normalizedSql);
    }

    private boolean looksLikeSqlQuestion(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        if (SQL_LIKE_PREFIX.matcher(question).find()) {
            return true;
        }
        Matcher matcher = SQL_TOKEN_PATTERN.matcher(question);
        int tokenHits = 0;
        while (matcher.find()) {
            tokenHits++;
            if (tokenHits >= 4) {
                return true;
            }
        }
        return false;
    }

    private boolean isHighValueSql(String sql) {
        String normalized = sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        int score = 0;
        if (normalized.startsWith("with ")) {
            score += 2;
        }
        int joinCount = countKeyword(normalized, "\\bjoin\\b");
        if (joinCount >= 2) {
            score += 3;
        } else if (joinCount == 1) {
            score += 1;
        }
        if (Pattern.compile("\\bover\\s*\\(").matcher(normalized).find()) {
            score += 3;
        }
        if (Pattern.compile("\\(\\s*select\\b").matcher(normalized).find()) {
            score += 2;
        }
        if (Pattern.compile("\\b(union|exists)\\b").matcher(normalized).find()) {
            score += 2;
        }
        if (Pattern.compile("\\bhaving\\b").matcher(normalized).find()) {
            score += 1;
        }
        if (Pattern.compile("\\bcase\\b").matcher(normalized).find()) {
            score += 1;
        }
        if (Pattern.compile("\\bgroup\\s+by\\b").matcher(normalized).find()) {
            score += 1;
        }
        if (normalized.length() >= 220) {
            score += 1;
        }
        return score >= 3;
    }

    private int countKeyword(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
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
