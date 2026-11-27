package org.sqlagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.Map;

@Component
public class OllamaLlmGateway implements LlmGateway {

    private static final Logger log = LoggerFactory.getLogger(OllamaLlmGateway.class);
    private final RestTemplate restTemplate;

    @Value("${ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${ollama.model:qwen2.5:3b}")
    private String ollamaModel;

    public OllamaLlmGateway() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000000);
        factory.setReadTimeout(3000000);
        this.restTemplate = new RestTemplate(factory);
    }

    @Override
    public String generate(String prompt) {
        Map<String, Object> request = new HashMap<>();
        request.put("model", ollamaModel);
        request.put("prompt", prompt);
        request.put("stream", false);

        try {
            Map response = restTemplate.postForObject(
                    ollamaBaseUrl + "/api/generate",
                    request,
                    Map.class
            );
            if (response == null) {
                return "";
            }
            Object responseText = response.get("response");
            log.info("Ollama 原始返回: {}", responseText);
            return responseText == null ? "" : String.valueOf(responseText);
        } catch (Exception e) {
            log.error("调用 Ollama 失败，prompt={}", prompt, e);
            throw e;
        }
    }
}
