package org.sqlagent.db;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SqlCleaner {

    public static String clean(String sql) {

        if (sql == null) {
            return "";
        }

        sql = extractSql(sql);

        if (sql.startsWith("(")
                && sql.endsWith(")")) {

            sql = sql.substring(
                    1,
                    sql.length() - 1
            );
        }

        return sql.trim();
    }

    public static String extractSql(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }

        String normalized = content.trim();

        Matcher sqlBlockMatcher = Pattern.compile("```sql\\s*(.*?)```", Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
                .matcher(normalized);
        if (sqlBlockMatcher.find()) {
            return sqlBlockMatcher.group(1).trim();
        }

        Matcher anyBlockMatcher = Pattern.compile("```\\s*(.*?)```", Pattern.DOTALL).matcher(normalized);
        if (anyBlockMatcher.find()) {
            return anyBlockMatcher.group(1).trim();
        }

        Matcher statementMatcher = Pattern.compile("(?is)(\\bwith\\b[\\s\\S]*?;|\\bselect\\b[\\s\\S]*?;)").matcher(normalized);
        String lastSql = null;
        while (statementMatcher.find()) {
            lastSql = statementMatcher.group(1);
        }
        if (lastSql != null) {
            return lastSql.trim();
        }

        return normalized
                .replace("```sql", "")
                .replace("```", "")
                .trim();
    }
}