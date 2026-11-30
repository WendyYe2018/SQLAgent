package org.sqlagent.retrieval.prompt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PromptContextAssembler {

    private static final Logger log = LoggerFactory.getLogger(PromptContextAssembler.class);

    /**
     * 基于粗粒度 token 预算裁剪四类上下文，避免 prompt 爆长。
     */
    public PromptSlices fitPromptBudget(
            String schemaContext,
            String sampleRowsContext,
            String examplesContext,
            String sopContext,
            int maxTokens) {
        return fitPromptBudget(
                schemaContext,
                sampleRowsContext,
                examplesContext,
                sopContext,
                maxTokens,
                new PromptBudgetRatios(0.55, 0.25, 0.15, 0.10)
        );
    }

    public PromptSlices fitPromptBudget(
            String schemaContext,
            String sampleRowsContext,
            String examplesContext,
            String sopContext,
            int maxTokens,
            PromptBudgetRatios ratios) {
        int effectiveMax = Math.max(maxTokens, 1200);
        int schemaBudget = (int) (effectiveMax * ratios.schemaRatio());
        int sampleRowsBudget = (int) (effectiveMax * ratios.sampleRowsRatio());
        int examplesBudget = (int) (effectiveMax * ratios.examplesRatio());
        int sopBudget = (int) (effectiveMax * ratios.sopRatio());

        String schema = trimByTokenBudget(schemaContext, schemaBudget);
        String sampleRows = trimByTokenBudget(sampleRowsContext, sampleRowsBudget);
        String examples = trimByTokenBudget(examplesContext, examplesBudget);
        String sop = trimByTokenBudget(sopContext, sopBudget);
        log.info("Prompt 预算裁剪：maxTokens={}，schemaBudget={}，sampleBudget={}，examplesBudget={}，sopBudget={}，schemaChars={}，sampleChars={}，examplesChars={}，sopChars={}",
                effectiveMax,
                schemaBudget,
                sampleRowsBudget,
                examplesBudget,
                sopBudget,
                schema == null ? 0 : schema.length(),
                sampleRows == null ? 0 : sampleRows.length(),
                examples == null ? 0 : examples.length(),
                sop == null ? 0 : sop.length());

        return new PromptSlices(
                schema == null || schema.isBlank() ? "- empty schema context" : schema,
                sampleRows == null || sampleRows.isBlank() ? "- no sample rows" : sampleRows,
                examples == null || examples.isBlank() ? "- no similar question-sql examples" : examples,
                sop == null || sop.isBlank() ? "- no SOP found for this database" : sop
        );
    }

    private String trimByTokenBudget(String content, int maxTokens) {
        if (content == null || content.isBlank() || maxTokens <= 0) {
            return "";
        }
        if (approximateTokens(content) <= maxTokens) {
            return content;
        }

        String[] lines = content.split("\\R");
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            String candidate = builder + line + "\n";
            if (approximateTokens(candidate) > maxTokens) {
                break;
            }
            builder.append(line).append("\n");
        }

        String result = builder.toString().trim();
        if (!result.isBlank()) {
            return result + "\n-- context truncated by token budget --";
        }
        return "";
    }

    private int approximateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        return Math.max(1, text.length() / 4);
    }

    public record PromptSlices(
            String schemaContext,
            String sampleRowsContext,
            String examplesContext,
            String sopContext) {}

    public record PromptBudgetRatios(
            double schemaRatio,
            double sampleRowsRatio,
            double examplesRatio,
            double sopRatio) {}
}
