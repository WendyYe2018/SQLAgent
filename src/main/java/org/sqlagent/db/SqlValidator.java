package org.sqlagent.db;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public class SqlValidator {

    /**
     * SQL 安全校验策略（只允许只读查询）：
     * 1) 非空；
     * 2) 仅允许 SELECT / WITH 开头；
     * 3) 禁止多语句；
     * 4) 禁止 DML / DDL / 执行类关键字。
     */
    public static  void validate(String sql){
        if (sql == null || sql.isBlank()) {
            throw new RuntimeException("Empty SQL");
        }

        String normalized = sql.replaceAll("(?s)^\\s*/\\*.*?\\*/\\s*", "").trim();
        String head = normalized.toLowerCase();
        if (!(head.startsWith("select") || head.startsWith("with"))) {
            throw new RuntimeException("Only SELECT/WITH query is allowed");
        }

        if (head.contains(";")) {
            String withoutTrailingSemicolon = head.endsWith(";") ? head.substring(0, head.length() - 1).trim() : head;
            if (withoutTrailingSemicolon.contains(";")) {
                throw new RuntimeException("Multiple SQL statements are not allowed");
            }
        }

        if (Pattern.compile("\\b(delete|update|insert|drop|truncate|alter|create|merge|grant|revoke|exec)\\b")
                .matcher(head)
                .find()) {

            throw new RuntimeException(
                    "Unsafe SQL"
            );
        }

        if (Pattern.compile("\\blimit\\b").matcher(head).find()) {
            throw new RuntimeException("SQL Server does not support LIMIT; use TOP instead");
        }
    }
}