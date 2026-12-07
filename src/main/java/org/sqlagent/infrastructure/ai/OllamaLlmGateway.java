package org.sqlagent.infrastructure.ai;

import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class OllamaLlmGateway implements LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(OllamaLlmGateway.class);
    private final ChatLanguageModel chatLanguageModel;
    private final String ollamaModel;

    public OllamaLlmGateway(
            @Value("${ollama.base-url:http://localhost:11434}") String ollamaBaseUrl,
            @Value("${ollama.model:qwen2.5:3b}") String ollamaModel,
            @Value("${ollama.timeout-seconds:300}") long timeoutSeconds) {
        this.ollamaModel = ollamaModel;
        this.chatLanguageModel = OllamaChatModel.builder()
                .baseUrl(ollamaBaseUrl)
                .modelName(ollamaModel)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .build();
    }

    @Override
    public String generate(String prompt) {
        try {
            String responseText = chatLanguageModel.generate(prompt);
            log.info("Ollama 返回(model={}): {}", ollamaModel, responseText);
            return responseText == null ? "" : responseText;
        } catch (Exception e) {
            log.error("调用 Ollama 失败，prompt={}", prompt, e);
            throw e;
        }
    }
}
