package org.sqlagent.retrieval.enhancer;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.sqlagent.retrieval.util.TimeParseUtil;

import java.util.List;

@Component
@Order(1000)
public class DefaultNamespaceQueryEnhancer implements NamespaceQueryEnhancer {

    private final TimeParseUtil timeParseUtil;

    public DefaultNamespaceQueryEnhancer(TimeParseUtil timeParseUtil) {
        this.timeParseUtil = timeParseUtil;
    }

    @Override
    public boolean supports(String namespace) {
        return true;
    }

    @Override
    public QueryEnhancement enhance(String namespace, String question) {
        String normalized = timeParseUtil.normalizeQuestion(question);
        return new QueryEnhancement(
                normalized,
                normalized,
                List.of(),
                List.of(),
                "default_normalize_only"
        );
    }
}
