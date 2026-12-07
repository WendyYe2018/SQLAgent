package org.sqlagent.storage.metadata;

import org.sqlagent.config.NamespaceDdlCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class DatabaseMetadataService {

    private static final Logger log = LoggerFactory.getLogger(DatabaseMetadataService.class);
    private static final Set<String> PROMPT_INTERNAL_TABLES = Set.of("PromptTraceFeedback");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DatabaseContextHolder databaseContextHolder;

    @Autowired
    private NamespaceDdlCatalog namespaceDdlCatalog;

    private volatile String activeDatabaseName = "Taobao";
    private volatile String activeNamespace = "taobao";

    /**
     * 显式切换 metadata 服务当前数据库上下文。
     * 该值会参与 @Cacheable 的 key，确保不同库的 schema 缓存隔离。
     */
    public void setActiveDatabaseName(String databaseName) {
        setActiveContext("default", databaseName);
    }

    public void setActiveContext(String namespace, String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return;
        }
        this.activeNamespace = namespace == null || namespace.isBlank()
                ? "default"
                : namespace.trim().toLowerCase();
        this.activeDatabaseName = databaseName.trim();
        this.jdbcTemplate = databaseContextHolder.getJdbcTemplate(this.activeDatabaseName);
    }

    public String getActiveDatabaseName() {
        return activeDatabaseName;
    }

    public String getActiveNamespace() {
        return activeNamespace;
    }


    @Cacheable(value = "schema", key = "#root.target.activeNamespace + '::' + #root.target.activeDatabaseName")
    public String getSchema() {
        refreshDatabaseContext();

        try {
            SchemaSnapshot snapshot = loadSchemaSnapshot();
            StringBuilder schema = new StringBuilder();

            for (var entry : snapshot.tables().entrySet()) {
                String tableName = entry.getKey();
                schema.append("Table: ")
                       .append(tableName)
                       .append("\n");

                String tableComment = getTableComment(tableName);
                if (tableComment != null && !tableComment.isBlank()) {
                   schema.append("Table comment:\n");
                   schema.append("- ").append(tableComment).append("\n");
                }

                schema.append("Columns:\n");
                for (String column : entry.getValue()) {
                   String dataType = snapshot.columnTypes().getOrDefault(tableName, Map.of()).getOrDefault(column, "unknown");
                   schema.append("- ")
                           .append(column)
                           .append(" (")
                           .append(dataType)
                           .append(")\n");
                }

                String relationships = getTableRelationships(tableName);
                if (!relationships.isBlank()) {
                   schema.append("Relationships:\n");
                   schema.append(relationships);
                }
                schema.append("\n");
            }

            return schema.toString();
        } catch (Exception e) {
            log.error("查询数据库 schema 失败", e);
            throw e;
        }
    }

    @Cacheable(value = "sampleRowsContext", key = "#root.target.activeNamespace + '::' + #root.target.activeDatabaseName")
    public String getSampleRowsContext() {
        refreshDatabaseContext();
        try {
            SchemaSnapshot snapshot = loadSchemaSnapshot();
            StringBuilder sampleRows = new StringBuilder();
            for (var entry : snapshot.tables().entrySet()) {
                String tableName = entry.getKey();
                sampleRows.append("Table: ").append(tableName).append("\n");
                sampleRows.append("Sample rows:\n");

                List<String> sampleColumns = filterSampleColumns(entry.getValue(), snapshot.columnTypes().getOrDefault(tableName, Map.of()));
                List<Map<String, Object>> rows = getSampleRows(tableName, sampleColumns);
                if (rows.isEmpty()) {
                   sampleRows.append("- no data\n\n");
                   continue;
                }
                for (Map<String, Object> row : rows) {
                   sampleRows.append("- ").append(truncateMapText(String.valueOf(row), 400)).append("\n");
                }
                sampleRows.append("\n");
            }
            String result = sampleRows.toString().trim();
            return result.isBlank() ? "- no sample rows" : result;
        } catch (Exception e) {
            log.error("查询样例行失败", e);
            throw e;
        }
    }

    private String getTableComment(String tableName) {
        String commentFromResource = loadResourceComment(tableName);
        String commentFromDatabase = getTableCommentFromDatabase(tableName);
        if (commentFromResource == null && commentFromDatabase == null) {
            return null;
        }
        StringBuilder combined = new StringBuilder();
        if (commentFromResource != null) {
            combined.append(commentFromResource);
        }
        if (commentFromDatabase != null) {
            if (!combined.isEmpty()) {
                combined.append(" ");
            }
            combined.append(commentFromDatabase);
        }
        return combined.toString().isBlank() ? null : combined.toString();
    }

    private String getTableCommentFromDatabase(String tableName) {
        String sql = "SELECT CAST(value AS NVARCHAR(MAX)) AS table_comment "
                + "FROM sys.extended_properties "
                + "WHERE major_id = OBJECT_ID(?) "
                + "AND minor_id = 0 "
                + "AND name = 'MS_Description'";
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, tableName);
            if (rows.isEmpty()) {
                return null;
            }
            Object value = rows.get(0).get("table_comment");
            return value == null ? null : value.toString();
        } catch (Exception e) {
            log.debug("读取表注释失败，table={}", tableName, e);
            return null;
        }
    }

    private String loadResourceComment(String tableName) {
        try {
            ClassPathResource resource = new ClassPathResource("table/" + tableName + ".txt");
            if (!resource.exists()) {
                return null;
            }
            try (InputStream inputStream = resource.getInputStream()) {
                return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException e) {
            log.debug("读取 resource 表注释失败，table={}", tableName, e);
            return null;
        }
    }

    public String getTableRelationships(String tableName) {
        String sql = "SELECT OBJECT_NAME(fkc.parent_object_id) AS table_name, "
                + "COL_NAME(fkc.parent_object_id, fkc.parent_column_id) AS column_name, "
                + "OBJECT_NAME(fkc.referenced_object_id) AS referenced_table_name, "
                + "COL_NAME(fkc.referenced_object_id, fkc.referenced_column_id) AS referenced_column_name "
                + "FROM sys.foreign_key_columns fkc "
                + "WHERE OBJECT_NAME(fkc.parent_object_id) = ? "
                + "ORDER BY COL_NAME(fkc.parent_object_id, fkc.parent_column_id)";

        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, tableName);
            if (rows.isEmpty()) {
                return "- no foreign keys\n";
            }

            StringBuilder builder = new StringBuilder();
            for (Map<String, Object> row : rows) {
                builder.append("- ")
                        .append(row.get("column_name"))
                        .append(" -> ")
                        .append(row.get("referenced_table_name"))
                        .append(".")
                        .append(row.get("referenced_column_name"))
                        .append("\n");
            }
            return builder.toString();
        } catch (Exception e) {
            log.warn("读取外键关系失败，table={}", tableName, e);
            return "- no foreign keys\n";
        }
    }

    private List<String> filterSampleColumns(List<String> columns, Map<String, String> columnTypeMap) {
        List<String> result = new ArrayList<>();
        for (String column : columns) {
            String dataType = columnTypeMap.getOrDefault(column, "");
            if (isLargePayloadType(dataType)) {
                continue;
            }
            result.add(column);
        }
        return result;
    }

    private boolean isLargePayloadType(String dataType) {
        if (dataType == null || dataType.isBlank()) {
            return false;
        }
        String normalized = dataType.trim().toLowerCase();
        return normalized.contains("varbinary")
                || normalized.contains("binary")
                || normalized.contains("image")
                || normalized.contains("text")
                || normalized.contains("ntext")
                || normalized.contains("xml");
    }

    private List<Map<String, Object>> getSampleRows(String tableName, List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            return List.of();
        }
        try {
            String quotedColumns = String.join(", ", columns);
            String sql = "SELECT TOP 3 " + quotedColumns + " FROM " + tableName;
            return jdbcTemplate.queryForList(sql);
        } catch (Exception e) {
            log.warn("读取表样例数据失败，table={}", tableName, e);
            return List.of();
        }
    }

    private SchemaSnapshot loadSchemaSnapshot() {
        NamespaceDdlCatalog.NamespaceSelection selection = namespaceDdlCatalog.resolve(activeNamespace);
        Set<String> allowedTables = selection.tableSetLowerCase();
        String schemaSql = "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE "
                + "FROM INFORMATION_SCHEMA.COLUMNS "
                + "ORDER BY TABLE_NAME, COLUMN_NAME";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(schemaSql);
        Map<String, List<String>> tables = new LinkedHashMap<>();
        Map<String, Map<String, String>> columnTypes = new LinkedHashMap<>();

        for (Map<String, Object> row : rows) {
            String table = row.get("TABLE_NAME").toString();
            if (isPromptInternalTable(table)) {
                continue;
            }
            String tableLowerCase = table.toLowerCase();
            if (!allowedTables.isEmpty() && !allowedTables.contains(tableLowerCase)) {
                continue;
            }
            if (!tables.containsKey(table) && tables.size() >= NamespaceDdlCatalog.MAX_DDL_TABLES_PER_NAMESPACE) {
                continue;
            }
            String column = row.get("COLUMN_NAME").toString();
            String dataType = row.get("DATA_TYPE") == null ? "unknown" : row.get("DATA_TYPE").toString();
            tables.computeIfAbsent(table, k -> new ArrayList<>()).add(column);
            columnTypes.computeIfAbsent(table, k -> new LinkedHashMap<>()).put(column, dataType);
        }
        return new SchemaSnapshot(tables, columnTypes);
    }

    private boolean isPromptInternalTable(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return false;
        }
        for (String internalTable : PROMPT_INTERNAL_TABLES) {
            if (internalTable.equalsIgnoreCase(tableName.trim())) {
                return true;
            }
        }
        return false;
    }

    private void refreshDatabaseContext() {
        String currentDatabase = databaseContextHolder.getCurrentDatabase();
        if (currentDatabase != null && !currentDatabase.isBlank()) {
            NamespaceDdlCatalog.NamespaceSelection selection = namespaceDdlCatalog.resolve(activeNamespace);
            String resolvedDatabase = selection.database();
            if (resolvedDatabase == null || resolvedDatabase.isBlank()) {
                resolvedDatabase = currentDatabase;
            }
            activeDatabaseName = resolvedDatabase;
            jdbcTemplate = databaseContextHolder.getJdbcTemplate(resolvedDatabase);
        }
    }

    private String truncateMapText(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen) + "...(truncated)";
    }

    private record SchemaSnapshot(
            Map<String, List<String>> tables,
            Map<String, Map<String, String>> columnTypes) {}
}