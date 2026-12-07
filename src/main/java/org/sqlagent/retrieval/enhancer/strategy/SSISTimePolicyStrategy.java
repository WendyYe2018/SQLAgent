package org.sqlagent.retrieval.enhancer.strategy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.sqlagent.retrieval.util.TimeParseUtil;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class SSISTimePolicyStrategy implements TimePolicyStrategy {

    private static final Pattern ALERT_TIME_PATTERN = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,3})?)?)\\b");
    private static final DateTimeFormatter ALERT_TIME_MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter ALERT_TIME_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ALERT_TIME_MINUTES = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final TimeParseUtil timeParseUtil;
    private final int incidentWindowHours;

    public SSISTimePolicyStrategy(
            TimeParseUtil timeParseUtil,
            @Value("${app.retrieval.enhancer.ssis.incident-window-hours:1}") int incidentWindowHours) {
        this.timeParseUtil = timeParseUtil;
        this.incidentWindowHours = Math.max(1, incidentWindowHours);
    }

    @Override
    public TimePolicyResult apply(String normalizedQuestion) {
        List<LocalDateTime> incidentTimes = timeParseUtil.extractTimesByLlm(
                normalizedQuestion,
                "Extract all SSIS incident timestamps from user text.",
                raw -> timeParseUtil.parseStandardTimestamp(raw, ALERT_TIME_MILLIS, ALERT_TIME_SECONDS, ALERT_TIME_MINUTES)
        );
        if (incidentTimes.isEmpty()) {
            incidentTimes = timeParseUtil.extractTimesByRegex(
                    normalizedQuestion,
                    ALERT_TIME_PATTERN,
                    raw -> timeParseUtil.parseStandardTimestamp(raw, ALERT_TIME_MILLIS, ALERT_TIME_SECONDS, ALERT_TIME_MINUTES)
            );
        }
        if (incidentTimes.isEmpty()) {
            return new TimePolicyResult(List.of(), List.of(), "ssis_no_incident_time");
        }

        List<IncidentWindow> windows = new ArrayList<>();
        for (LocalDateTime incidentTime : incidentTimes) {
            windows.add(new IncidentWindow(
                    incidentTime,
                    incidentTime.minusHours(incidentWindowHours),
                    incidentTime.plusHours(incidentWindowHours)
            ));
        }
        return new TimePolicyResult(windows, incidentTimes, "ssis_incident_time_window_applied");
    }
}
