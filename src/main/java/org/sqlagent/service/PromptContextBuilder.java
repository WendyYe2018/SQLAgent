package org.sqlagent.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
public class PromptContextBuilder {

    private final EmbeddingService embeddingService;
    private final SchemaService schemaService;

    public PromptContextBuilder(EmbeddingService embeddingService, SchemaService schemaService) {
        this.embeddingService = embeddingService;
        this.schemaService = schemaService;
    }

    public String buildSchemaContext(String question) {
        String recalledSchema = embeddingService.findRelevantSchema(question);
        List<String> recalledTableNames = extractTableNames(recalledSchema);
        String liveSchema = schemaService.getSchema();
        if (recalledTableNames.isEmpty()) {
            return liveSchema;
        }
        String filteredLiveSchema = filterSchemaByTables(liveSchema, recalledTableNames);
        return filteredLiveSchema == null || filteredLiveSchema.isBlank() ? liveSchema : filteredLiveSchema;
    }

    public String buildExampleSchemaContext() {
        String recalledSchema = embeddingService.findRelevantSchema("推荐问题生成");
        List<String> recalledTableNames = extractTableNames(recalledSchema);
        String liveSchema = schemaService.getSchema();
        if (recalledTableNames.isEmpty()) {
            return liveSchema;
        }
        String filteredLiveSchema = filterSchemaByTables(liveSchema, recalledTableNames);
        return filteredLiveSchema == null || filteredLiveSchema.isBlank() ? liveSchema : filteredLiveSchema;
    }

    public String buildSampleRowsContext(String schemaContext) {
        String sampleRows = extractSampleRowsBlocks(schemaContext);
        if (!sampleRows.equals("- no sample rows")) {
            return sampleRows;
        }

        return extractSampleRowsBlocks(schemaService.getSchema());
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

    private List<String> extractTableNames(String recalledSchema) {
        if (recalledSchema == null || recalledSchema.isBlank()) {
            return List.of();
        }
        String[] lines = recalledSchema.split("\\R");
        Set<String> names = new LinkedHashSet<>();
        for (String line : lines) {
            if (!line.startsWith("Table: ")) {
                continue;
            }
            String tableName = line.substring("Table: ".length()).trim();
            if (!tableName.isBlank()) {
                names.add(tableName);
            }
        }
        return new ArrayList<>(names);
    }

    private String filterSchemaByTables(String fullSchema, List<String> tableNames) {
        if (fullSchema == null || fullSchema.isBlank() || tableNames == null || tableNames.isEmpty()) {
            return fullSchema;
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String name : tableNames) {
            targets.add(name.toLowerCase());
        }

        String[] lines = fullSchema.split("\\R");
        List<String> matchedBlocks = new ArrayList<>();
        StringBuilder currentBlock = new StringBuilder();
        String currentTable = null;

        for (String line : lines) {
            if (line.startsWith("Table: ")) {
                appendIfMatched(matchedBlocks, currentBlock, currentTable, targets);
                currentBlock.setLength(0);
                currentTable = line.substring("Table: ".length()).trim();
            }
            currentBlock.append(line).append("\n");
        }
        appendIfMatched(matchedBlocks, currentBlock, currentTable, targets);

        return matchedBlocks.isEmpty() ? "" : String.join("\n", matchedBlocks).trim();
    }

    private void appendIfMatched(List<String> matchedBlocks, StringBuilder currentBlock, String currentTable, Set<String> targets) {
        if (currentBlock.isEmpty() || currentTable == null || currentTable.isBlank()) {
            return;
        }
        if (targets.contains(currentTable.toLowerCase())) {
            matchedBlocks.add(currentBlock.toString().trim());
        }
    }
}
