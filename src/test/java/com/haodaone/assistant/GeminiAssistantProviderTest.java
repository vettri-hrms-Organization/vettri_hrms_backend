package com.haodaone.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiAssistantProviderTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final AiProvider.ModelTool BALANCE = new AiProvider.ModelTool("get_my_leave_balance", "Leave balance.",
            Map.of("type", "object", "properties", Map.of(), "required", List.of(), "additionalProperties", false));
    private static final AiProvider.ModelTool PAYSLIP = new AiProvider.ModelTool("get_my_payslip", "Payslip.",
            Map.of("type", "object", "properties", Map.of()));

    @Test
    void sendsSystemInstructionToolsAndKeyHeaderAndParsesAFunctionCall() throws Exception {
        AtomicReference<String> payload = new AtomicReference<>();
        AtomicReference<String> key = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer server = startServer("""
                {"candidates":[{"content":{"role":"model","parts":[
                  {"functionCall":{"name":"get_my_leave_balance","args":{}},"thoughtSignature":"sig-1"}]}}]}
                """, 200, payload, key, path);
        try {
            var provider = provider(server, "gemini", false);
            AiProvider.ModelTurn turn = provider.chat(List.of(
                    AiProvider.ModelMessage.system("Today is Monday."),
                    AiProvider.ModelMessage.user("What is my balance?")), List.of(BALANCE, PAYSLIP));

            assertThat(turn.toolCalls()).containsExactly(new AiProvider.ToolCall("get_my_leave_balance", Map.of(), "sig-1"));
            assertThat(key.get()).isEqualTo("test-key");
            assertThat(path.get()).isEqualTo("/v1beta/models/test-model:generateContent");
            JsonNode request = objectMapper.readTree(payload.get());
            assertThat(request.path("systemInstruction").path("parts").get(0).path("text").asText())
                    .contains("Never invent Vettri-specific workflows").contains("Today is Monday.");
            assertThat(request.path("contents")).hasSize(1);
            assertThat(request.path("contents").get(0).path("role").asText()).isEqualTo("user");
            JsonNode declarations = request.path("tools").get(0).path("functionDeclarations");
            assertThat(declarations).hasSize(1); // payslip tool withheld on the free-tier default
            assertThat(declarations.get(0).path("parametersJsonSchema").path("additionalProperties").asBoolean(true)).isFalse();
            assertThat(request.path("generationConfig").path("thinkingConfig").path("thinkingBudget").asInt()).isZero();
            assertThat(payload.get()).doesNotContain("test-key");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsToolResultsAsFunctionResponsesWithTheSignatureAndMasksAmounts() throws Exception {
        AtomicReference<String> payload = new AtomicReference<>();
        HttpServer server = startServer("""
                {"candidates":[{"content":{"parts":[{"text":"You have 8 days left."}]}}]}
                """, 200, payload, new AtomicReference<>(), new AtomicReference<>());
        try {
            var provider = provider(server, "gemini", false);
            var turn = provider.chat(List.of(
                    AiProvider.ModelMessage.user("Last month my net pay was ₹45,000. Leave balance?"),
                    AiProvider.ModelMessage.assistantToolCalls(List.of(new AiProvider.ToolCall("get_my_leave_balance", Map.of(), "sig-1"))),
                    AiProvider.ModelMessage.tool("get_my_leave_balance", "{\"remainingDays\":8}")), List.of(BALANCE));

            assertThat(turn.content()).isEqualTo("You have 8 days left.");
            assertThat(turn.toolCalls()).isEmpty();
            JsonNode contents = objectMapper.readTree(payload.get()).path("contents");
            assertThat(contents).hasSize(3);
            assertThat(contents.get(0).path("parts").get(0).path("text").asText()).contains("[amount hidden]").doesNotContain("45,000");
            assertThat(contents.get(1).path("role").asText()).isEqualTo("model");
            assertThat(contents.get(1).path("parts").get(0).path("thoughtSignature").asText()).isEqualTo("sig-1");
            JsonNode response = contents.get(2).path("parts").get(0).path("functionResponse");
            assertThat(response.path("name").asText()).isEqualTo("get_my_leave_balance");
            assertThat(response.path("response").path("result").path("remainingDays").asInt()).isEqualTo(8);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void payDataCanBeAllowedExplicitly() throws Exception {
        var provider = new GeminiAssistantProvider(objectMapper, "gemini", "https://example.test", "k", "m", 0.2, 512, -1, true, Duration.ofSeconds(5));
        JsonNode request = provider.buildPayload(List.of(AiProvider.ModelMessage.user("₹45,000")), List.of(PAYSLIP));
        assertThat(request.path("tools").get(0).path("functionDeclarations")).hasSize(1);
        assertThat(request.path("contents").get(0).path("parts").get(0).path("text").asText()).isEqualTo("₹45,000");
        assertThat(request.path("generationConfig").has("thinkingConfig")).isFalse();
    }

    @Test
    void rateLimitsAndEmptyAnswersBecomeAProviderError() throws Exception {
        HttpServer limited = startServer("{\"error\":{\"code\":429}}", 429, new AtomicReference<>(), new AtomicReference<>(), new AtomicReference<>());
        try {
            assertThatThrownBy(() -> provider(limited, "gemini", false).chat(List.of(AiProvider.ModelMessage.user("hi")), List.of()))
                    .isInstanceOf(AssistantProviderException.class);
        } finally {
            limited.stop(0);
        }
        HttpServer blocked = startServer("{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}", 200, new AtomicReference<>(), new AtomicReference<>(), new AtomicReference<>());
        try {
            assertThatThrownBy(() -> provider(blocked, "gemini", false).chat(List.of(AiProvider.ModelMessage.user("hi")), List.of()))
                    .isInstanceOf(AssistantProviderException.class);
        } finally {
            blocked.stop(0);
        }
    }

    @Test
    void needsTheGeminiProviderAKeyAndHttps() {
        assertThat(new GeminiAssistantProvider(objectMapper, "gemini", "https://generativelanguage.googleapis.com", "k", "gemini-2.5-flash", 0.2, 1024, 0, false, Duration.ofSeconds(60)).isConfigured()).isTrue();
        assertThat(new GeminiAssistantProvider(objectMapper, "ollama", "https://generativelanguage.googleapis.com", "k", "gemini-2.5-flash", 0.2, 1024, 0, false, Duration.ofSeconds(60)).isConfigured()).isFalse();
        assertThat(new GeminiAssistantProvider(objectMapper, "gemini", "https://generativelanguage.googleapis.com", " ", "gemini-2.5-flash", 0.2, 1024, 0, false, Duration.ofSeconds(60)).isConfigured()).isFalse();
        assertThat(new GeminiAssistantProvider(objectMapper, "gemini", "http://evil.example", "k", "gemini-2.5-flash", 0.2, 1024, 0, false, Duration.ofSeconds(60)).isConfigured()).isFalse();
        assertThat(new GeminiAssistantProvider(objectMapper, "gemini", "https://generativelanguage.googleapis.com", "k", "../x", 0.2, 1024, 0, false, Duration.ofSeconds(60)).isConfigured()).isFalse();
    }

    @Test
    void routerPicksTheConfiguredProvider() {
        var ollama = new OllamaAssistantProvider(objectMapper, "gemini", "http://127.0.0.1:11434", "m", 0.2, 128, Duration.ofSeconds(5), Duration.ofSeconds(5));
        var gemini = new GeminiAssistantProvider(objectMapper, "gemini", "https://generativelanguage.googleapis.com", "k", "gemini-2.5-flash", 0.2, 1024, 0, false, Duration.ofSeconds(60));
        assertThat(new RoutingAiProvider("gemini", ollama, gemini).providerName()).isEqualTo("gemini");
        assertThat(new RoutingAiProvider("gemini", ollama, gemini).isConfigured()).isTrue();
        assertThat(new RoutingAiProvider("ollama", ollama, gemini).providerName()).isEqualTo("ollama");
    }

    private GeminiAssistantProvider provider(HttpServer server, String name, boolean allowPay) {
        return new GeminiAssistantProvider(objectMapper, name, "http://127.0.0.1:" + server.getAddress().getPort(),
                "test-key", "test-model", 0.2, 512, 0, allowPay, Duration.ofSeconds(5));
    }

    private HttpServer startServer(String response, int status, AtomicReference<String> payload,
                                   AtomicReference<String> key, AtomicReference<String> path) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/", exchange -> {
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            key.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            path.set(exchange.getRequestURI().getPath());
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
