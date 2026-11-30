package org.sqlagent.retrieval.sop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.sqlagent.storage.sop.SopDocumentStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SopRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(SopRetrievalService.class);
    private final SopDocumentStore sopDocumentStore;

    public SopRetrievalService(SopDocumentStore sopDocumentStore) {
        this.sopDocumentStore = sopDocumentStore;
    }

    /**
     * 读取数据库对应 SOP，并做“先召回再注入”：
     * 1) 扫描 resources/rag/<database>/*.txt
     * 2) 基于 question 做关键词相关性打分
     * 3) 仅返回 topN（建议 1~3）
     */
    public SopRetrievalResult retrieveRelevantDatabaseSop(String databaseName, String question, int topN) {
        if (databaseName == null || databaseName.isBlank()) {
            return new SopRetrievalResult("- no SOP found for this database", 0, 0, 0, 0, "");
        }

        String normalized = databaseName.trim().toLowerCase();
        log.info("开始 SOP 召回：database={}，topN={}，question={}", normalized, topN, preview(question, 120));

        try {
            List<SopDocumentStore.SopDocument> documents = sopDocumentStore.loadByDatabase(normalized);
            if (documents.isEmpty()) {
                log.warn("未找到 SOP 文件：database={}", normalized);
                return new SopRetrievalResult("- no SOP found for this database", 0, 0, 0, 0, "");
            }
            log.info("扫描到 SOP 文件：count={}，database={}", documents.size(), normalized);

            List<SopDoc> docs = new ArrayList<>();
            for (SopDocumentStore.SopDocument document : documents) {
                String content = document.content().trim();
                if (content.isBlank()) {
                    continue;
                }
                String fileName = document.fileName() == null ? "" : document.fileName();
                int score = relevanceScore(question, fileName, content);
                docs.add(new SopDoc(fileName, content, score));
            }
            if (docs.isEmpty()) {
                log.warn("SOP 文件存在但内容为空：database={}", normalized);
                return new SopRetrievalResult("- no SOP found for this database", 0, 0, 0, 0, "");
            }

            int limit = Math.max(1, Math.min(topN, 3));
            docs.sort(Comparator
                    .comparingInt((SopDoc d) -> d.score).reversed()
                    .thenComparing(d -> d.fileName));

            StringBuilder builder = new StringBuilder();
            List<String> selectedFiles = new ArrayList<>();
            int used = 0;
            for (SopDoc doc : docs) {
                if (used >= limit) {
                    break;
                }
                log.info("命中 SOP：file={}，score={}", doc.fileName, doc.score);
                builder.append("SOP File: ").append(doc.fileName).append("\n");
                builder.append(doc.content).append("\n\n");
                selectedFiles.add(doc.fileName);
                used++;
            }

            String result = builder.toString().trim();
            String selectedFileNames = selectedFiles.stream()
                    .filter(name -> name != null && !name.isBlank())
                    .collect(Collectors.joining(","));
            int topScore = docs.get(0).score;
            int secondScore = docs.size() > 1 ? docs.get(1).score : 0;
            double confidence = calculateConfidence(topScore, secondScore, docs.size());
            log.info("SOP 召回完成：selected={}，contextChars={}，topScore={}，secondScore={}，confidence={}",
                    used, result.length(), topScore, secondScore, confidence);
            if (result.isBlank()) {
                return new SopRetrievalResult("- no SOP found for this database", 0, topScore, secondScore, used, selectedFileNames);
            }
            return new SopRetrievalResult(result, confidence, topScore, secondScore, used, selectedFileNames);
        } catch (Exception e) {
            log.error("SOP 召回异常：database={}", normalized, e);
            return new SopRetrievalResult("- no SOP found for this database", 0, 0, 0, 0, "");
        }
    }

    public String loadRelevantDatabaseSop(String databaseName, String question, int topN) {
        return retrieveRelevantDatabaseSop(databaseName, question, topN).context();
    }

    private int relevanceScore(String question, String fileName, String content) {
        if (question == null || question.isBlank()) {
            return 0;
        }
        String q = question.toLowerCase(Locale.ROOT);
        String fn = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String text = content == null ? "" : content.toLowerCase(Locale.ROOT);

        String[] tokens = Pattern.compile("[^\\p{L}\\p{N}_]+")
                .split(q);

        int score = 0;
        for (String token : tokens) {
            if (token == null || token.isBlank() || token.length() < 2) {
                continue;
            }
            if (fn.contains(token)) {
                score += 3;
            }
            if (text.contains(token)) {
                score += 1;
            }
        }
        List<String> errorCodes = extractErrorCodes(question);
        for (String code : errorCodes) {
            String lowered = code.toLowerCase(Locale.ROOT);
            if (fn.contains(lowered)) {
                score += 8;
            }
            if (text.contains(lowered)) {
                score += 5;
            }
        }
        return score;
    }

    private List<String> extractErrorCodes(String question) {
        List<String> result = new ArrayList<>();
        if (question == null || question.isBlank()) {
            return result;
        }
        Matcher matcher = Pattern.compile("([A-Za-z]{2,}(?:_[A-Za-z0-9]+){1,})").matcher(question);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token != null && !token.isBlank()) {
                result.add(token);
            }
        }
        return result;
    }

    private record SopDoc(String fileName, String content, int score) {}

    private double calculateConfidence(int topScore, int secondScore, int totalDocs) {
        if (topScore <= 0 || totalDocs <= 0) {
            return 0d;
        }
        double base = Math.min(1d, topScore / 12d);
        double margin = Math.max(0d, topScore - secondScore);
        double marginBoost = Math.min(0.2d, margin / Math.max(1d, topScore) * 0.2d);
        return Math.min(1d, base + marginBoost);
    }

    public record SopRetrievalResult(
            String context,
            double confidence,
            int topScore,
            int secondScore,
            int selectedCount,
            String selectedFileNames) {}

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
