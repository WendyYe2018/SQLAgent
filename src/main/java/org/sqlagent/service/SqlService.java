package org.sqlagent.service;

import org.springframework.stereotype.Service;
import org.sqlagent.config.DatabaseContextHolder;

import java.util.List;
import java.util.Map;

@Service
public class SqlService {

    private final DatabaseContextHolder databaseContextHolder;

    public SqlService(DatabaseContextHolder databaseContextHolder) {
        this.databaseContextHolder = databaseContextHolder;
    }

    public List<Map<String, Object>> execute(String sql) {
        return databaseContextHolder.getCurrentJdbcTemplate().queryForList(sql);
    }
}