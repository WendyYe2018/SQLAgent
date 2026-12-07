package org.sqlagent.retrieval.enhancer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.sqlagent.retrieval.enhancer.strategy.ErrorCodeResolveStrategy;
import org.sqlagent.retrieval.enhancer.strategy.SSISErrorCodeResolveStrategy;
import org.sqlagent.retrieval.enhancer.strategy.SSISTimePolicyStrategy;
import org.sqlagent.retrieval.enhancer.strategy.TimePolicyStrategy;
import org.sqlagent.retrieval.util.TimeParseUtil;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

@Component
@Order(100)
public class SSISNamespaceEnhancer implements NamespaceQueryEnhancer {

    private static final Logger log = LoggerFactory.getLogger(SSISNamespaceEnhancer.class);
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final TimeParseUtil timeParseUtil;
    private final TimePolicyStrategy ssisTimePolicyStrategy;
    private final SSISErrorCodeResolveStrategy ssisErrorCodeResolveStrategy;

    public SSISNamespaceEnhancer(
            TimeParseUtil timeParseUtil,
            SSISTimePolicyStrategy ssisTimePolicyStrategy,
            SSISErrorCodeResolveStrategy ssisErrorCodeResolveStrategy) {
        this.timeParseUtil = timeParseUtil;
        this.ssisTimePolicyStrategy = ssisTimePolicyStrategy;
        this.ssisErrorCodeResolveStrategy = ssisErrorCodeResolveStrategy;
    }

    @Override
    public boolean supports(String namespace) {
        String normalized = namespace == null ? "" : namespace.trim().toLowerCase(Locale.ROOT);
        return normalized.contains("ssis");
    }

    @Override
    public QueryEnhancement enhance(String namespace, String question) {
        String normalizedQuestion = timeParseUtil.normalizeQuestion(question);
        TimePolicyStrategy.TimePolicyResult timePolicy = ssisTimePolicyStrategy.apply(normalizedQuestion);
        List<LocalDateTime> timestamps = timePolicy.incidentTimes();
        if (timestamps.isEmpty()) {
            return new QueryEnhancement(
                    normalizedQuestion,
                    normalizedQuestion,
                    List.of(),
                    List.of(),
                    timePolicy.reason()
            );
        }

        SSISErrorCodeResolveStrategy.ErrorCodeResolveResult codeResolution =
                ssisErrorCodeResolveStrategy.resolve(normalizedQuestion, timePolicy.windows());
        List<String> errorCodes = codeResolution.errorCodes();
        if (errorCodes.isEmpty()) {
            return new QueryEnhancement(
                    normalizedQuestion,
                    normalizedQuestion,
                    List.of(),
                    timestamps,
                    codeResolution.reason()
            );
        }

        String keywordLine = "Priority keywords: " + String.join(", ", errorCodes);
        String questionForSop = normalizedQuestion.isBlank()
                ? keywordLine
                : normalizedQuestion + "\n" + keywordLine;
        String windowPreview = timePolicy.windows().stream()
                .map(window -> formatTime(window.startTime()) + " ~ " + formatTime(window.endTime()))
                .collect(Collectors.joining("; "));
        log.info("SSIS 查询增强完成：namespace={}，timestamps={}，timeWindows={}，errorCodes={}，timePolicy={}，errorPolicy={}",
                namespace, timestamps.size(), windowPreview, String.join(",", errorCodes), timePolicy.reason(), codeResolution.reason());
        return new QueryEnhancement(
                normalizedQuestion,
                questionForSop,
                errorCodes,
                timestamps,
                "ssis_error_code_enriched"
        );
    }

    private String formatTime(LocalDateTime value) {
        return value == null ? "" : TIME_FORMATTER.format(value);
    }
}
