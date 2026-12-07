package org.sqlagent.retrieval.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.sqlagent.infrastructure.ai.LlmGateway;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class TimeParseUtil {

    private static final Logger log = LoggerFactory.getLogger(TimeParseUtil.class);

    private final LlmGateway llmGateway;

    public TimeParseUtil(LlmGateway llmGateway) {
        this.llmGateway = llmGateway;
    }

    public String normalizeQuestion(String question) {
        if (question == null) {
            return "";
        }
        return question.replaceAll("\\s+", " ").trim();
    }

    public List<LocalDateTime> extractTimesByRegex(String text, Pattern pattern, Function<String, LocalDateTime> parser) {
        if (text == null || text.isBlank() || pattern == null || parser == null) {
            return List.of();
        }
        List<LocalDateTime> result = new ArrayList<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            LocalDateTime parsed = parser.apply(raw.trim());
            if (parsed != null) {
                result.add(parsed);
            }
        }
        return dedupe(result);
    }

    public List<LocalDateTime> extractTimesByLlm(String question, String llmInstruction, Function<String, LocalDateTime> parser) {
        if (question == null || question.isBlank() || parser == null) {
            return List.of();
        }
        String prompt = (llmInstruction == null || llmInstruction.isBlank()
                ? "Extract all timestamps from user text."
                : llmInstruction.trim())
                + "\n"
                + "Output one timestamp per line in format yyyy-MM-dd HH:mm:ss.SSS.\n"
                + "If no timestamp exists, output NONE only.\n\n"
                + "User text:\n" + question;
        try {
            String reply = llmGateway.generate(prompt);
            if (reply == null || reply.isBlank()) {
                return List.of();
            }
            List<LocalDateTime> result = new ArrayList<>();
            String[] lines = reply.replace("\r", "\n").split("\n+");
            for (String line : lines) {
                String raw = line == null ? "" : line.trim();
                if (raw.isBlank() || "NONE".equalsIgnoreCase(raw)) {
                    continue;
                }
                LocalDateTime parsed = parser.apply(raw);
                if (parsed != null) {
                    result.add(parsed);
                }
            }
            return dedupe(result);
        } catch (Exception e) {
            log.debug("LLM 时间解析失败：reason={}", e.getMessage());
            return List.of();
        }
    }

    public LocalDateTime parseStandardTimestamp(
            String raw,
            DateTimeFormatter millisFormatter,
            DateTimeFormatter secondsFormatter,
            DateTimeFormatter minutesFormatter) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.replace('T', ' ');
        try {
            if (normalized.contains(".")) {
                int dot = normalized.indexOf('.');
                String left = normalized.substring(0, dot);
                String right = normalized.substring(dot + 1);
                if (right.length() > 3) {
                    right = right.substring(0, 3);
                } else if (right.length() == 1) {
                    right = right + "00";
                } else if (right.length() == 2) {
                    right = right + "0";
                }
                return LocalDateTime.parse(left + "." + right, millisFormatter);
            }
            if (normalized.length() == 16 && minutesFormatter != null) {
                return LocalDateTime.parse(normalized, minutesFormatter).withSecond(0).withNano(0);
            }
            return LocalDateTime.parse(normalized, secondsFormatter);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private List<LocalDateTime> dedupe(List<LocalDateTime> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<LocalDateTime> set = new LinkedHashSet<>(values);
        return new ArrayList<>(set);
    }
}
