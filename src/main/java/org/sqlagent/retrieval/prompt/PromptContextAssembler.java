package org.sqlagent.retrieval.prompt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.sqlagent.storage.metadata.DatabaseMetadataService;

import java.util.ArrayList;
import java.util.List;

@Service
public class PromptContextAssembler {

    private static final Logger log = LoggerFactory.getLogger(PromptContextAssembler.class);

    private final DatabaseMetadataService databaseMetadataService;

    public PromptContextAssembler(DatabaseMetadataService databaseMetadataService) {
        this.databaseMetadataService = databaseMetadataService;
    }

    /**
     * schema 上下文来源统一收敛到 DatabaseMetadataService。
     * 说明：QuestionSqlVectorStore 不再参与 schema 召回，只负责 question-sql 记忆。
     */
    public String buildSchemaContext(String question) {
        String schema = databaseMetadataService.getSchema();
        log.info("Schema 上下文已装配：question={}，schemaChars={}", preview(question, 120), schema == null ? 0 : schema.length());
        return schema;
    }

    /**
     * 从 schema 文本中提取 sample rows 片段，减少提示词长度。
     */
    public String buildSampleRowsContext(String schemaContext) {
        String sampleRows = extractSampleRowsBlocks(schemaContext);
        if (!sampleRows.equals("- no sample rows")) {
            log.info("Sample rows 从当前 schema 提取成功：chars={}", sampleRows.length());
            return sampleRows;
        }

        String fallback = extractSampleRowsBlocks(databaseMetadataService.getSchema());
        log.info("Sample rows 使用兜底 schema 提取：chars={}", fallback.length());
        return fallback;
    }

    /**
     * 基于粗粒度 token 预算裁剪四类上下文，避免 prompt 爆长。
     */
    public PromptSlices fitPromptBudget(
            String schemaContext,
            String sampleRowsContext,
            String examplesContext,
            String sopContext,
            int maxTokens) {
        int effectiveMax = Math.max(maxTokens, 1200);
        int schemaBudget = (int) (effectiveMax * 0.55);
        int sampleRowsBudget = (int) (effectiveMax * 0.25);
        int examplesBudget = (int) (effectiveMax * 0.15);
        int sopBudget = (int) (effectiveMax * 0.10);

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

    private String extractSampleRowsBlocks(String schemaText) {
        if (schemaText == null || schemaText.isBlank()) {
            return "- no sample rows";
        }

        String[] lines = schemaText.split("\\R");
        List<String> blocks = new ArrayList<>();
        String currentTable = null;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("Table: ")) {
                currentTable = line.substring("Table: ".length()).trim();
                continue;
            }

            if (line.startsWith("Sample rows (top 3):") || line.startsWith("Sample rows (top 10):")) {
                StringBuilder block = new StringBuilder();
                block.append("Table: ").append(currentTable == null || currentTable.isBlank() ? "unknown" : currentTable).append("\n");
                block.append("Sample rows:\n");
                int j = i + 1;
                while (j < lines.length) {
                    String sampleLine = lines[j];
                    if (sampleLine.startsWith("- ")) {
                        block.append(sampleLine).append("\n");
                        j++;
                        continue;
                    }
                    break;
                }
                blocks.add(block.toString().trim());
            }
        }

        return blocks.isEmpty() ? "- no sample rows" : String.join("\n\n", blocks);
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
