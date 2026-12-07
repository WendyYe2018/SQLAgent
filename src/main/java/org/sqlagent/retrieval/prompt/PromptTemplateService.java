package org.sqlagent.retrieval.prompt;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
public class PromptTemplateService {

    @Value("${app.prompt.namespace-system-file:promote.txt}")
    private String namespaceSystemFileName;

    public String loadPrompt(String fileName) {

        ClassPathResource resource =
                new ClassPathResource(
                        "prompts/" + fileName);

        try {
            return new String(
                    resource.getInputStream()
                            .readAllBytes(),
                    StandardCharsets.UTF_8
            );
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public String loadNamespaceSystemPrompt(String namespace) {
        String normalizedNamespace = (namespace == null || namespace.isBlank())
                ? "default"
                : namespace.trim().toLowerCase(Locale.ROOT);
        String configuredFileName = (namespaceSystemFileName == null || namespaceSystemFileName.isBlank())
                ? "promote.txt"
                : namespaceSystemFileName.trim();
        String[] candidates = configuredFileName.equalsIgnoreCase("promote.txt")
                ? new String[]{"promote.txt", "prompt.txt"}
                : new String[]{configuredFileName, "promote.txt", "prompt.txt"};

        for (String fileName : candidates) {
            ClassPathResource resource = new ClassPathResource("rag/" + normalizedNamespace + "/" + fileName);
            if (!resource.exists()) {
                continue;
            }
            try {
                String content = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                if (!content.isBlank()) {
                    return content;
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        return "Namespace: " + normalizedNamespace + "\n"
                + "Namespace system prompt file is missing. Create rag/" + normalizedNamespace + "/" + configuredFileName
                + " and provide business rules.";
    }
}