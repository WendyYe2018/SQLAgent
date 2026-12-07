package org.sqlagent.infrastructure.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.sqlagent.infrastructure.db.DatabaseContextHolder;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
public class PromptTraceStore {

    private static final Logger log = LoggerFactory.getLogger(PromptTraceStore.class);
    private final DatabaseContextHolder databaseContextHolder;
    private final ConcurrentMap<String, Boolean> initializedDatabases = new ConcurrentHashMap<>();

    public PromptTraceStore(DatabaseContextHolder databaseContextHolder) {
        this.databaseContextHolder = databaseContextHolder;
    }

    public String savePromptTrace(
            String question,
            String databaseName,
            double sopScore,
            double metadataScore,
            double memoryScore,
            String route,
            boolean useMemoryExamples,
            String promptContent,
            String sopFileNames,
            String enhancementReason,
            String sopRetrievalQuery,
            String enhancementTimestamps) {
        ensureTable();
        String traceId = UUID.randomUUID().toString();
        JdbcTemplate jdbc = databaseContextHolder.getCurrentJdbcTemplate();
        String sql = "INSERT INTO dbo.PromptTraceFeedback (" +
                "trace_id, question, database_name, sop_score, metadata_score, memory_score, route, use_memory_examples, prompt_content, sop_file_names, enhancement_reason, sop_retrieval_query, enhancement_timestamps" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbc.update(
                sql,
                traceId,
                safe(question),
                safe(databaseName),
                sopScore,
                metadataScore,
                memoryScore,
                safe(route),
                useMemoryExamples,
                safe(promptContent),
                safe(sopFileNames),
                safe(enhancementReason),
                safe(sopRetrievalQuery),
                safe(enhancementTimestamps)
        );
        return traceId;
    }

    public boolean submitCustomerFeedback(String traceId, Integer score, String comment) {
        if (traceId == null || traceId.isBlank()) {
            return false;
        }
        ensureTable();
        JdbcTemplate jdbc = databaseContextHolder.getCurrentJdbcTemplate();
        int affected = jdbc.update(
                "UPDATE dbo.PromptTraceFeedback " +
                        "SET customer_score = ?, customer_comment = ?, rated_at = SYSUTCDATETIME() " +
                        "WHERE trace_id = ?",
                score,
                safe(comment),
                traceId.trim()
        );
        return affected > 0;
    }

    public void updateExecutionResult(String traceId, String generatedSql, String executionStatus, String errorMessage) {
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        ensureTable();
        databaseContextHolder.getCurrentJdbcTemplate().update(
                "UPDATE dbo.PromptTraceFeedback " +
                        "SET generated_sql = ?, execution_status = ?, error_message = ? " +
                        "WHERE trace_id = ?",
                safe(generatedSql),
                safe(executionStatus),
                safe(errorMessage),
                traceId.trim()
        );
    }

    public TraceRecord findTraceRecord(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return null;
        }
        ensureTable();
        JdbcTemplate jdbc = databaseContextHolder.getCurrentJdbcTemplate();
        return jdbc.query(
                "SELECT trace_id, question, generated_sql, database_name, execution_status FROM dbo.PromptTraceFeedback WHERE trace_id = ?",
                rs -> {
                    if (!rs.next()) {
                        return null;
                    }
                    return new TraceRecord(
                            rs.getString("trace_id"),
                            rs.getString("question"),
                            rs.getString("generated_sql"),
                            rs.getString("database_name"),
                            rs.getString("execution_status")
                    );
                },
                traceId.trim()
        );
    }

    private void ensureTable() {
        String db = databaseContextHolder.getCurrentDatabase();
        String key = (db == null || db.isBlank()) ? "default" : db.trim().toLowerCase();
        if (initializedDatabases.putIfAbsent(key, true) != null) {
            return;
        }
        try {
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF OBJECT_ID('dbo.PromptTraceFeedback', 'U') IS NULL " +
                            "BEGIN " +
                            "CREATE TABLE dbo.PromptTraceFeedback (" +
                            "id BIGINT IDENTITY(1,1) NOT NULL PRIMARY KEY, " +
                            "trace_id VARCHAR(64) NOT NULL UNIQUE, " +
                            "question NVARCHAR(MAX) NOT NULL, " +
                            "database_name NVARCHAR(128) NULL, " +
                            "sop_score FLOAT NOT NULL, " +
                            "metadata_score FLOAT NOT NULL, " +
                            "memory_score FLOAT NOT NULL, " +
                            "route VARCHAR(32) NOT NULL, " +
                            "use_memory_examples BIT NOT NULL, " +
                            "prompt_content NVARCHAR(MAX) NOT NULL, " +
                            "sop_file_names NVARCHAR(1000) NULL, " +
                            "enhancement_reason NVARCHAR(256) NULL, " +
                            "sop_retrieval_query NVARCHAR(MAX) NULL, " +
                            "enhancement_timestamps NVARCHAR(1000) NULL, " +
                            "generated_sql NVARCHAR(MAX) NULL, " +
                            "execution_status VARCHAR(64) NULL, " +
                            "error_message NVARCHAR(2000) NULL, " +
                            "created_at DATETIME2 NOT NULL DEFAULT SYSUTCDATETIME(), " +
                            "customer_score INT NULL, " +
                            "customer_comment NVARCHAR(1000) NULL, " +
                            "rated_at DATETIME2 NULL " +
                            "); " +
                            "END"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'id') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD id BIGINT IDENTITY(1,1) NOT NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF EXISTS (" +
                            "SELECT 1 FROM sys.key_constraints kc " +
                            "JOIN sys.tables t ON kc.parent_object_id = t.object_id " +
                            "WHERE kc.[type] = 'PK' " +
                            "AND t.name = 'PromptTraceFeedback' " +
                            "AND SCHEMA_NAME(t.schema_id) = 'dbo' " +
                            "AND NOT EXISTS (" +
                            "SELECT 1 FROM sys.index_columns ic " +
                            "JOIN sys.columns c ON c.object_id = ic.object_id AND c.column_id = ic.column_id " +
                            "WHERE ic.object_id = kc.parent_object_id " +
                            "AND ic.index_id = kc.unique_index_id " +
                            "AND c.name = 'id')) " +
                            "BEGIN " +
                            "DECLARE @pkName SYSNAME; " +
                            "SELECT TOP 1 @pkName = kc.name " +
                            "FROM sys.key_constraints kc " +
                            "JOIN sys.tables t ON kc.parent_object_id = t.object_id " +
                            "WHERE kc.[type] = 'PK' " +
                            "AND t.name = 'PromptTraceFeedback' " +
                            "AND SCHEMA_NAME(t.schema_id) = 'dbo'; " +
                            "IF @pkName IS NOT NULL EXEC('ALTER TABLE dbo.PromptTraceFeedback DROP CONSTRAINT [' + @pkName + ']'); " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD CONSTRAINT PK_PromptTraceFeedback PRIMARY KEY (id); " +
                            "END"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF NOT EXISTS (" +
                            "SELECT 1 FROM sys.indexes " +
                            "WHERE name = 'UX_PromptTraceFeedback_trace_id' " +
                            "AND object_id = OBJECT_ID('dbo.PromptTraceFeedback')) " +
                            "CREATE UNIQUE INDEX UX_PromptTraceFeedback_trace_id ON dbo.PromptTraceFeedback(trace_id)"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'generated_sql') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD generated_sql NVARCHAR(MAX) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'execution_status') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD execution_status VARCHAR(64) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'error_message') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD error_message NVARCHAR(2000) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'sop_file_names') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD sop_file_names NVARCHAR(1000) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'enhancement_reason') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD enhancement_reason NVARCHAR(256) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'sop_retrieval_query') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD sop_retrieval_query NVARCHAR(MAX) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'enhancement_timestamps') IS NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback ADD enhancement_timestamps NVARCHAR(1000) NULL"
            );
            databaseContextHolder.getCurrentJdbcTemplate().execute(
                    "IF COL_LENGTH('dbo.PromptTraceFeedback', 'retry_context') IS NOT NULL " +
                            "ALTER TABLE dbo.PromptTraceFeedback DROP COLUMN retry_context"
            );
        } catch (Exception e) {
            initializedDatabases.remove(key);
            log.error("创建 PromptTraceFeedback 表失败，database={}", key, e);
            throw e;
        }
    }

    private String safe(String text) {
        return text == null ? "" : text;
    }

    public record TraceRecord(
            String traceId,
            String question,
            String generatedSql,
            String databaseName,
            String executionStatus) {}
}
