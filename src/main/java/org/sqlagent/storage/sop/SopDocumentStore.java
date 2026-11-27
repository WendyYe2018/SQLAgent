package org.sqlagent.storage.sop;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Component
public class SopDocumentStore {

    private static final Logger log = LoggerFactory.getLogger(SopDocumentStore.class);

    public List<SopDocument> loadByDatabase(String databaseName) {
        if (databaseName == null || databaseName.isBlank()) {
            return List.of();
        }
        String normalized = databaseName.trim().toLowerCase(Locale.ROOT);
        String pattern = "classpath*:rag/" + normalized + "/*.txt";

        try {
            PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
            Resource[] resources = resolver.getResources(pattern);
            if (resources == null || resources.length == 0) {
                return List.of();
            }

            List<SopDocument> docs = new ArrayList<>();
            for (Resource resource : resources) {
                if (!resource.exists()) {
                    continue;
                }
                byte[] bytes = resource.getInputStream().readAllBytes();
                String content = new String(bytes, StandardCharsets.UTF_8);
                String fileName = resource.getFilename() == null ? "" : resource.getFilename();
                docs.add(new SopDocument(fileName, content));
            }
            return docs;
        } catch (Exception e) {
            log.warn("加载 SOP 文档失败：database={}，pattern={}", normalized, pattern, e);
            return List.of();
        }
    }

    public record SopDocument(String fileName, String content) {}
}
