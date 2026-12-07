package org.sqlagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class NamespaceDdlCatalog {

    private static final Logger log = LoggerFactory.getLogger(NamespaceDdlCatalog.class);
    public static final int MAX_DDL_TABLES_PER_NAMESPACE = 20;

    private final Map<String, NamespaceDdlProfile> profiles;
    private final Map<String, RoutingWeightProfile> confidenceProfiles;
    private final String defaultDatabaseName;

    public NamespaceDdlCatalog(
            ObjectMapper objectMapper,
            @Value("${app.namespace-ddl-json:config/namespace-ddl.json}") String namespaceDdlJsonPath,
            @Value("${app.database-name:Taobao}") String defaultDatabaseName) {
        NamespaceDdlConfigRoot root = loadConfigRoot(objectMapper, namespaceDdlJsonPath);
        this.profiles = normalizeProfiles(root);
        this.confidenceProfiles = normalizeConfidenceProfiles(root);
        this.defaultDatabaseName = defaultDatabaseName;
    }

    public NamespaceSelection resolve(String namespaceOrDatabase) {
        String normalized = normalize(namespaceOrDatabase);
        for (Map.Entry<String, NamespaceDdlProfile> entry : profiles.entrySet()) {
            String key = normalize(entry.getKey());
            NamespaceDdlProfile profile = entry.getValue();
            if (profile == null) {
                continue;
            }
            if (key.equals(normalized) || equalsIgnoreCase(profile.getDatabase(), namespaceOrDatabase)) {
                String database = safe(profile.getDatabase());
                if (database.isBlank()) {
                    database = safe(namespaceOrDatabase);
                }
                if (database.isBlank()) {
                    database = safe(defaultDatabaseName);
                }
                return new NamespaceSelection(
                        key.isBlank() ? normalize(database) : key,
                        database,
                        sanitizeTables(profile.getTables())
                );
            }
        }

        String fallback = safe(namespaceOrDatabase);
        if (fallback.isBlank()) {
            fallback = safe(defaultDatabaseName);
        }
        if (fallback.isBlank()) {
            fallback = "Taobao";
        }
        return new NamespaceSelection(normalize(fallback), fallback, List.of());
    }

    public RoutingWeights resolveRoutingWeights(String namespace) {
        String normalizedNamespace = normalize(namespace);
        RoutingWeightProfile profile = confidenceProfiles.get(normalizedNamespace);
        if (profile == null) {
            return new RoutingWeights(0.55d, 0.30d, 0.15d);
        }
        return new RoutingWeights(
                normalizeWeight(profile.getSopWeight()),
                normalizeWeight(profile.getDdlWeight()),
                normalizeWeight(profile.getExampleWeight())
        );
    }

    public record NamespaceSelection(String namespace, String database, List<String> tables) {
        public Set<String> tableSetLowerCase() {
            Set<String> set = new LinkedHashSet<>();
            for (String table : tables) {
                if (table != null && !table.isBlank()) {
                    set.add(table.trim().toLowerCase(Locale.ROOT));
                }
            }
            return set;
        }
    }

    public record RoutingWeights(double sopWeight, double ddlWeight, double exampleWeight) {}

    private List<String> sanitizeTables(List<String> rawTables) {
        if (rawTables == null || rawTables.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (String rawTable : rawTables) {
            String table = safe(rawTable);
            if (table.isBlank()) {
                continue;
            }
            String lowerCaseTable = table.toLowerCase(Locale.ROOT);
            if (dedup.add(lowerCaseTable)) {
                result.add(table);
            }
            if (result.size() >= MAX_DDL_TABLES_PER_NAMESPACE) {
                break;
            }
        }
        return result;
    }

    private String normalize(String text) {
        return safe(text).toLowerCase(Locale.ROOT);
    }

    private String safe(String text) {
        return text == null ? "" : text.trim();
    }

    private boolean equalsIgnoreCase(String left, String right) {
        return safe(left).equalsIgnoreCase(safe(right));
    }

    private NamespaceDdlConfigRoot loadConfigRoot(ObjectMapper objectMapper, String jsonPath) {
        String path = safe(jsonPath);
        if (path.isBlank()) {
            path = "config/namespace-ddl.json";
        }
        ClassPathResource resource = new ClassPathResource(path);
        if (!resource.exists()) {
            log.warn("namespace DDL 配置文件不存在: {}", path);
            return new NamespaceDdlConfigRoot();
        }
        try (InputStream inputStream = resource.getInputStream()) {
            NamespaceDdlConfigRoot root = objectMapper.readValue(inputStream, NamespaceDdlConfigRoot.class);
            return root == null ? new NamespaceDdlConfigRoot() : root;
        } catch (IOException e) {
            throw new IllegalStateException("读取 namespace DDL JSON 配置失败: " + path, e);
        }
    }

    private Map<String, NamespaceDdlProfile> normalizeProfiles(NamespaceDdlConfigRoot root) {
        if (root == null || root.getProfiles() == null) {
            return Map.of();
        }
        Map<String, NamespaceDdlProfile> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, NamespaceDdlProfile> entry : root.getProfiles().entrySet()) {
            String key = normalize(entry.getKey());
            if (key.isBlank() || entry.getValue() == null) {
                continue;
            }
            normalized.put(key, entry.getValue());
        }
        return normalized;
    }

    private Map<String, RoutingWeightProfile> normalizeConfidenceProfiles(NamespaceDdlConfigRoot root) {
        if (root == null || root.getConfidenceProfiles() == null) {
            return Map.of();
        }
        Map<String, RoutingWeightProfile> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, RoutingWeightProfile> entry : root.getConfidenceProfiles().entrySet()) {
            String key = normalize(entry.getKey());
            if (key.isBlank() || entry.getValue() == null) {
                continue;
            }
            normalized.put(key, entry.getValue());
        }
        return normalized;
    }

    private double normalizeWeight(Double weight) {
        if (weight == null || Double.isNaN(weight) || Double.isInfinite(weight) || weight < 0d) {
            return 0d;
        }
        return weight;
    }

    public static class NamespaceDdlConfigRoot {
        private Map<String, NamespaceDdlProfile> profiles = new LinkedHashMap<>();
        private Map<String, RoutingWeightProfile> confidenceProfiles = new LinkedHashMap<>();

        public Map<String, NamespaceDdlProfile> getProfiles() {
            return profiles;
        }

        public void setProfiles(Map<String, NamespaceDdlProfile> profiles) {
            this.profiles = profiles == null ? new LinkedHashMap<>() : profiles;
        }

        public Map<String, RoutingWeightProfile> getConfidenceProfiles() {
            return confidenceProfiles;
        }

        public void setConfidenceProfiles(Map<String, RoutingWeightProfile> confidenceProfiles) {
            this.confidenceProfiles = confidenceProfiles == null ? new LinkedHashMap<>() : confidenceProfiles;
        }
    }

    public static class NamespaceDdlProfile {
        private String database;
        private List<String> tables = new ArrayList<>();

        public String getDatabase() {
            return database;
        }

        public void setDatabase(String database) {
            this.database = database;
        }

        public List<String> getTables() {
            return tables;
        }

        public void setTables(List<String> tables) {
            this.tables = tables == null ? new ArrayList<>() : tables;
        }
    }

    public static class RoutingWeightProfile {
        private Double sopWeight;
        private Double ddlWeight;
        private Double exampleWeight;

        public Double getSopWeight() {
            return sopWeight;
        }

        public void setSopWeight(Double sopWeight) {
            this.sopWeight = sopWeight;
        }

        public Double getDdlWeight() {
            return ddlWeight;
        }

        public void setDdlWeight(Double ddlWeight) {
            this.ddlWeight = ddlWeight;
        }

        public Double getExampleWeight() {
            return exampleWeight;
        }

        public void setExampleWeight(Double exampleWeight) {
            this.exampleWeight = exampleWeight;
        }
    }
}
