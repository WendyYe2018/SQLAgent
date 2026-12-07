package org.sqlagent.infrastructure.db;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class DatabaseContextHolder {

    @Value("${spring.datasource.url:jdbc:sqlserver://localhost:1434;databaseName=Taobao;encrypt=false}")
    private String defaultJdbcUrl;

    @Value("${spring.datasource.username:sa}")
    private String username;

    @Value("${spring.datasource.password:}")
    private String password;

    @Value("${spring.datasource.driver-class-name:com.microsoft.sqlserver.jdbc.SQLServerDriver}")
    private String driverClassName;

    @Value("${app.database-name:Taobao}")
    private String defaultDatabaseName;

    private final Map<String, JdbcTemplate> jdbcByDatabase = new ConcurrentHashMap<>();
    private final Map<String, String> qdrantCollectionByDatabase = new ConcurrentHashMap<>();
    private volatile String currentDatabase;

    /**
     * 启动时注册默认数据库，保证系统有一个可用上下文。
     */
    @PostConstruct
    public void initialize() {
        String initialDatabase = defaultDatabaseName == null || defaultDatabaseName.isBlank() ? "Taobao" : defaultDatabaseName;
        currentDatabase = initialDatabase;
        registerDatabase(initialDatabase);
    }

    /**
     * 请求级切库入口：切换 currentDatabase，并确保 JDBC 与 collection 映射已注册。
     */
    public void setCurrentDatabase(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return;
        }
        currentDatabase = databaseName;
        registerDatabase(databaseName);
    }

    public String getCurrentDatabase() {
        return currentDatabase;
    }

    public JdbcTemplate getCurrentJdbcTemplate() {
        return getJdbcTemplate(currentDatabase);
    }

    /**
     * 按数据库名懒加载 JdbcTemplate，避免提前创建全部连接。
     */
    public JdbcTemplate getJdbcTemplate(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            databaseName = defaultDatabaseName;
        }
        return jdbcByDatabase.computeIfAbsent(databaseName, this::createJdbcTemplate);
    }

    public void registerCollection(String databaseName, String collectionName) {
        if (databaseName == null || databaseName.isBlank()) {
            return;
        }
        String key = databaseName.trim().toLowerCase(Locale.ROOT);
        String value = collectionName == null || collectionName.isBlank()
                ? key
                : collectionName.trim().toLowerCase(Locale.ROOT);
        qdrantCollectionByDatabase.put(key, value);
    }

    public String getCollectionName(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            databaseName = currentDatabase;
        }
        String normalized = databaseName.trim();
        String key = normalized.toLowerCase(Locale.ROOT);
        String explicit = qdrantCollectionByDatabase.get(key);
        if (explicit != null) {
            return explicit;
        }
        return normalized.toLowerCase(Locale.ROOT);
    }

    public void registerDatabase(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return;
        }
        String normalized = databaseName.trim();
        getJdbcTemplate(normalized);
        registerCollection(normalized, normalized);
    }

    private JdbcTemplate createJdbcTemplate(String databaseName) {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName(driverClassName);
        dataSource.setUrl(buildJdbcUrl(databaseName));
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        return new JdbcTemplate(dataSource);
    }

    /**
     * 在默认 JDBC URL 基础上替换 databaseName，实现多库复用同一连接配置模板。
     */
    private String buildJdbcUrl(String databaseName) {
        if (defaultJdbcUrl == null || defaultJdbcUrl.isBlank()) {
            return "jdbc:sqlserver://localhost:1434;databaseName=" + databaseName + ";encrypt=false";
        }
        String normalized = defaultJdbcUrl.trim();
        if (normalized.toLowerCase().contains("databasename=")) {
            return normalized.replaceAll("(?i)(databaseName=)[^;]+", "$1" + databaseName);
        }
        return normalized + ";databaseName=" + databaseName + ";encrypt=false";
    }
}
