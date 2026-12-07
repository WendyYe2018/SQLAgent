package org.sqlagent.db;

import org.sqlagent.infrastructure.db.DatabaseContextHolder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class SqlExecutor {

    private final DatabaseContextHolder databaseContextHolder;

    public SqlExecutor(DatabaseContextHolder databaseContextHolder) {
        this.databaseContextHolder = databaseContextHolder;
    }

    /**
     * 统一 SQL 执行入口：
     * 始终使用当前数据库上下文对应的 JdbcTemplate 执行查询。
     */
    public List<Map<String, Object>> execute(String sql) {
        return databaseContextHolder.getCurrentJdbcTemplate().queryForList(sql);
    }
}