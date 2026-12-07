package org.sqlagent.retrieval.enhancer.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SSISErrorCodeResolveStrategy implements ErrorCodeResolveStrategy {

    private static final Logger log = LoggerFactory.getLogger(SSISErrorCodeResolveStrategy.class);
    private static final Pattern ERROR_CODE_PATTERN = Pattern.compile("\\b([A-Za-z]{2,}(?:_[A-Za-z0-9]+)+)\\b");

    private final DatabaseContextHolder databaseContextHolder;

    public SSISErrorCodeResolveStrategy(DatabaseContextHolder databaseContextHolder) {
        this.databaseContextHolder = databaseContextHolder;
    }

    @Override
    public ErrorCodeResolveResult resolve(String normalizedQuestion, List<IncidentWindow> windows) {
        Set<String> directCodes = extractErrorCodes(normalizedQuestion);
        if (!directCodes.isEmpty()) {
            return new ErrorCodeResolveResult(new ArrayList<>(directCodes), "error_code_from_question");
        }
        if (windows == null || windows.isEmpty()) {
            return new ErrorCodeResolveResult(List.of(), "no_window_for_error_code_resolution");
        }

        Set<String> resolvedCodes = new LinkedHashSet<>();
        for (IncidentWindow window : windows) {
            String code = queryNearestErrorCode(window);
            if (code != null && !code.isBlank()) {
                resolvedCodes.add(code.trim());
            }
        }
        if (resolvedCodes.isEmpty()) {
            return new ErrorCodeResolveResult(List.of(), "error_code_not_found_in_window");
        }
        return new ErrorCodeResolveResult(new ArrayList<>(resolvedCodes), "error_code_resolved_from_summary");
    }

    private String queryNearestErrorCode(IncidentWindow window) {
        if (window == null || window.startTime() == null || window.endTime() == null || window.incidentTime() == null) {
            return null;
        }
        try {
            JdbcTemplate jdbc = databaseContextHolder.getCurrentJdbcTemplate();
            Timestamp startTs = Timestamp.valueOf(window.startTime());
            Timestamp endTs = Timestamp.valueOf(window.endTime());
            Timestamp incidentTs = Timestamp.valueOf(window.incidentTime());
            List<String> inWindow = jdbc.query(
                    "SELECT TOP 1 ErrorCode "
                            + "FROM dbo.SSISIR_ErrorSummary "
                            + "WHERE Status = 'Failed' "
                            + "AND StartTime BETWEEN ? AND ? "
                            + "ORDER BY ABS(DATEDIFF(second, StartTime, ?))",
                    (rs, rowNum) -> rs.getString("ErrorCode"),
                    startTs, endTs, incidentTs
            );
            if (!inWindow.isEmpty() && inWindow.get(0) != null && !inWindow.get(0).isBlank()) {
                return inWindow.get(0).trim();
            }
            return null;
        } catch (Exception e) {
            log.debug("按时间窗口解析 ErrorCode 失败：incident={}，start={}，end={}，reason={}",
                    window.incidentTime(), window.startTime(), window.endTime(), e.getMessage());
            return null;
        }
    }

    private Set<String> extractErrorCodes(String text) {
        Set<String> result = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        Matcher matcher = ERROR_CODE_PATTERN.matcher(text);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token != null && !token.isBlank()) {
                result.add(token.trim());
            }
        }
        return result;
    }

}
