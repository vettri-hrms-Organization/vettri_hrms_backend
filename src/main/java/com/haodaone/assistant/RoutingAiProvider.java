package com.haodaone.assistant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The AiProvider Ask Vettri uses: AI_PROVIDER=gemini sends questions to Google Gemini, anything else (default
 * "ollama") to the self-hosted Ollama server. Each provider still validates its own configuration.
 */
@Primary
@Component
public class RoutingAiProvider implements AiProvider {

    private final AiProvider active;

    public RoutingAiProvider(@Value("${app.assistant.ai.provider:ollama}") String provider,
                             OllamaAssistantProvider ollama,
                             GeminiAssistantProvider gemini) {
        this.active = "gemini".equalsIgnoreCase(provider == null ? "" : provider.trim()) ? gemini : ollama;
    }

    @Override
    public boolean isConfigured() {
        return active.isConfigured();
    }

    @Override
    public ModelTurn chat(List<ModelMessage> messages, List<ModelTool> tools) {
        return active.chat(messages, tools);
    }

    @Override
    public String providerName() {
        return active.providerName();
    }
}
