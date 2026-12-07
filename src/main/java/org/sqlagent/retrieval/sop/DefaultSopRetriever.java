package org.sqlagent.retrieval.sop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.sqlagent.storage.sop.SopDocumentStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@Order(1000)
public class DefaultSopRetriever {

    private static final Logger log = LoggerFactory.getLogger(DefaultSopRetriever.class);
    private static final Pattern WORD_TOKEN_PATTERN = Pattern.compile("[a-z0-9_]{2,}");
    private static final Pattern PAYLOAD_KEYWORD_PATTERN = Pattern.compile("(?im)^\\s*keyword\\s*[:：]\\s*(.+)$");

    protected final SopDocumentStore sopDocumentStore;

    @Value("${app.retrieval.sop.hybrid.sparse-weight:0.65}")
    private double sparseWeight;

    @Value("${app.retrieval.sop.hybrid.dense-weight:0.35}")
    private double denseWeight;

    @Value("${app.retrieval.sop.hybrid.min-score:0.08}")
    private double minHybridScore;

    @Value("${app.retrieval.sop.hybrid.keyword-boost:10}")
    private int keywordBoost;

    public DefaultSopRetriever(SopDocumentStore sopDocumentStore) {
        this.sopDocumentStore = sopDocumentStore;
    }

    public SopRetrievalResult retrieve(String namespace, String question, int topN) {
        if (namespace == null || namespace.isBlank()) {
            return emptyResult();
        }
        String normalized = namespace.trim().toLowerCase(Locale.ROOT);
        log.info("开始 SOP 召回(namespace retriever)：namespace={}，topN={}，question={}", normalized, topN, preview(question, 120));

        try {
            List<SopDocumentStore.SopDocument> documents = sopDocumentStore.loadByDatabase(normalized);
            if (documents.isEmpty()) {
                log.warn("未找到 SOP 文件：namespace={}", normalized);
                return emptyResult();
            }

            int denseLimit = Math.max(10, Math.min(64, documents.size() * 4));
            Map<String, Double> denseScoreByFile = sopDocumentStore.searchDenseScores(normalized, question, denseLimit);
            Set<String> queryKeywords = extractQueryKeywords(question);

            double normalizedSparseWeight = sanitizeWeight(sparseWeight);
            double normalizedDenseWeight = sanitizeWeight(denseWeight);
            double totalWeight = normalizedSparseWeight + normalizedDenseWeight;
            if (totalWeight <= 0d) {
                normalizedSparseWeight = 1d;
                normalizedDenseWeight = 0d;
                totalWeight = 1d;
            }
            normalizedSparseWeight = normalizedSparseWeight / totalWeight;
            normalizedDenseWeight = normalizedDenseWeight / totalWeight;

            List<SopDoc> docs = new ArrayList<>();
            for (SopDocumentStore.SopDocument document : documents) {
                String fileName = document.fileName() == null ? "" : document.fileName().trim();
                String content = document.content() == null ? "" : document.content().trim();
                if (fileName.isBlank() || content.isBlank()) {
                    continue;
                }

                int textRuleScore = relevanceScore(question, fileName, content);
                Set<String> payloadKeywords = extractPayloadKeywords(fileName, content);
                Set<String> matchedPayloadKeywords = matchPayloadKeywords(queryKeywords, payloadKeywords);
                int payloadKeywordScore = matchedPayloadKeywords.size() * Math.max(0, keywordBoost);

                int sparseRawScore = textRuleScore + payloadKeywordScore;
                double sparseScore = normalizeSparseScore(sparseRawScore);
                double denseScore = denseScoreByFile.getOrDefault(fileName.toLowerCase(Locale.ROOT), 0d);
                double hybridScore = normalizedSparseWeight * sparseScore + normalizedDenseWeight * denseScore;

                docs.add(new SopDoc(
                        fileName,
                        content,
                        sparseRawScore,
                        payloadKeywordScore,
                        sparseScore,
                        denseScore,
                        hybridScore,
                        matchedPayloadKeywords
                ));
            }

            if (docs.isEmpty()) {
                return emptyResult();
            }

            int limit = Math.max(1, Math.min(topN, 3));
            docs.sort(Comparator
                    .comparingDouble(SopDoc::hybridScore)
                    .thenComparingInt(SopDoc::sparseRawScore)
                    .reversed()
                    .thenComparing(SopDoc::fileName));

            StringBuilder builder = new StringBuilder();
            List<String> selectedFiles = new ArrayList<>();
            int used = 0;
            for (SopDoc doc : docs) {
                if (used >= limit) {
                    break;
                }
                if (doc.hybridScore() < Math.max(0d, minHybridScore)) {
                    continue;
                }
                log.info("命中 SOP：namespace={}，file={}，hybridScore={}，sparseRaw={}，payloadKeywordScore={}，matchedKeyWord={}，dense={}",
                        normalized,
                        doc.fileName(),
                        roundScore(doc.hybridScore()),
                        doc.sparseRawScore(),
                        doc.payloadKeywordScore(),
                        String.join(",", doc.matchedPayloadKeywords()),
                        roundScore(doc.denseScore()));
                builder.append("SOP File: ").append(doc.fileName()).append("\n");
                builder.append(doc.content()).append("\n\n");
                selectedFiles.add(doc.fileName());
                used++;
            }

            String result = builder.toString().trim();
            String selectedFileNames = selectedFiles.stream()
                    .filter(name -> name != null && !name.isBlank())
                    .collect(Collectors.joining(","));
            int topScore = toScorePoint(docs.get(0).hybridScore());
            int secondScore = docs.size() > 1 ? toScorePoint(docs.get(1).hybridScore()) : 0;
            double confidence = calculateConfidence(topScore, secondScore, docs.size());

            log.info("SOP 召回完成：namespace={}，selected={}，contextChars={}，topHybridPoint={}，secondHybridPoint={}，confidence={}",
                    normalized, used, result.length(), topScore, secondScore, confidence);

            if (result.isBlank()) {
                return new SopRetrievalResult("- no SOP found for this database", 0, topScore, secondScore, used, selectedFileNames);
            }
            return new SopRetrievalResult(result, confidence, topScore, secondScore, used, selectedFileNames);
        } catch (Exception e) {
            log.error("SOP 召回异常：namespace={}", normalized, e);
            return emptyResult();
        }
    }

    protected List<String> extractErrorCodes(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        Matcher matcher = Pattern.compile("([A-Za-z]{2,}(?:_[A-Za-z0-9]+){1,})").matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token != null && !token.isBlank()) {
                result.add(token);
            }
        }
        return result;
    }

    protected String normalizeKeyword(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\u4e00-\\u9fa5]+", "").trim();
    }

    protected SopRetrievalResult emptyResult() {
        return new SopRetrievalResult("- no SOP found for this database", 0, 0, 0, 0, "");
    }

    private Set<String> extractQueryKeywords(String question) {
        Set<String> keywords = new LinkedHashSet<>();
        if (question == null || question.isBlank()) {
            return keywords;
        }
        String lowered = question.toLowerCase(Locale.ROOT);
        keywords.addAll(extractSearchTokens(lowered));
        for (String code : extractErrorCodes(question)) {
            String token = normalizeKeyword(code);
            if (!token.isBlank()) {
                keywords.add(token);
            }
        }
        return keywords;
    }

    private Set<String> extractPayloadKeywords(String fileName, String content) {
        Set<String> keywords = new LinkedHashSet<>();
        String stem = fileName == null ? "" : fileName.replaceFirst("(?i)\\.txt$", "").trim().toLowerCase(Locale.ROOT);
        if (!stem.isBlank()) {
            keywords.add(stem);
        }

        Matcher matcher = PAYLOAD_KEYWORD_PATTERN.matcher(content == null ? "" : content);
        while (matcher.find()) {
            String line = matcher.group(1);
            if (line == null || line.isBlank()) {
                continue;
            }
            String[] parts = line.split("[,，;；|\\s]+");
            for (String part : parts) {
                String token = normalizeKeyword(part);
                if (!token.isBlank()) {
                    keywords.add(token);
                }
            }
        }

        for (String code : extractErrorCodes(content)) {
            String token = normalizeKeyword(code);
            if (!token.isBlank()) {
                keywords.add(token);
            }
        }
        return keywords;
    }

    private Set<String> matchPayloadKeywords(Set<String> queryKeywords, Set<String> payloadKeywords) {
        Set<String> matched = new LinkedHashSet<>();
        if (queryKeywords == null || payloadKeywords == null || queryKeywords.isEmpty() || payloadKeywords.isEmpty()) {
            return matched;
        }
        for (String queryKeyword : queryKeywords) {
            if (queryKeyword == null || queryKeyword.isBlank()) {
                continue;
            }
            if (payloadKeywords.contains(queryKeyword)) {
                matched.add(queryKeyword);
            }
        }
        return matched;
    }

    private int relevanceScore(String question, String fileName, String content) {
        if (question == null || question.isBlank()) {
            return 0;
        }
        String q = question.toLowerCase(Locale.ROOT);
        String fn = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String text = content == null ? "" : content.toLowerCase(Locale.ROOT);

        Set<String> tokens = extractSearchTokens(q);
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
        for (String code : extractErrorCodes(question)) {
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

    private Set<String> extractSearchTokens(String questionLowered) {
        Set<String> tokens = new LinkedHashSet<>();
        if (questionLowered == null || questionLowered.isBlank()) {
            return tokens;
        }
        String[] coarseTokens = Pattern.compile("[^\\p{L}\\p{N}_]+").split(questionLowered);
        for (String token : coarseTokens) {
            if (token != null && !token.isBlank() && token.length() >= 2) {
                tokens.add(token);
            }
        }
        Matcher matcher = WORD_TOKEN_PATTERN.matcher(questionLowered);
        while (matcher.find()) {
            String token = matcher.group();
            if (token != null && !token.isBlank() && token.length() >= 2) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private double sanitizeWeight(double weight) {
        if (Double.isNaN(weight) || Double.isInfinite(weight) || weight < 0d) {
            return 0d;
        }
        return weight;
    }

    private double normalizeSparseScore(int sparseRawScore) {
        if (sparseRawScore <= 0) {
            return 0d;
        }
        return Math.min(1d, sparseRawScore / 12d);
    }

    private int toScorePoint(double score) {
        double bounded = Math.max(0d, Math.min(1d, score));
        return (int) Math.round(bounded * 100d);
    }

    private double roundScore(double value) {
        return Math.round(value * 10000d) / 10000d;
    }

    private double calculateConfidence(int topScore, int secondScore, int totalDocs) {
        if (topScore <= 0 || totalDocs <= 0) {
            return 0d;
        }
        double base = Math.min(1d, topScore / 100d);
        double margin = Math.max(0d, (topScore - secondScore) / 100d);
        double marginBoost = Math.min(0.2d, margin * 0.5d);
        return Math.min(1d, base + marginBoost);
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

    private record SopDoc(
            String fileName,
            String content,
            int sparseRawScore,
            int payloadKeywordScore,
            double sparseScore,
            double denseScore,
            double hybridScore,
            Set<String> matchedPayloadKeywords) {}
}
