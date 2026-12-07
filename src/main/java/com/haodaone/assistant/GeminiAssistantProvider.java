package com.haodaone.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Ask Vettri through the Google Gemini API (generateContent with native function calling).
 *
 * Privacy: with a free-tier API key Google may use prompts and responses to improve its products. Unless
 * {@code app.assistant.ai.gemini.allow-pay-data} is true, this provider therefore never offers the salary and
 * payslip tools to the model and masks rupee amounts in any text it sends (quick answers keep working, because
 * they are answered by Vettri without the model).
 */
@Component
public class GeminiAssistantProvider implements AiProvider {
    private static final Logger log = LoggerFactory.getLogger(GeminiAssistantProvider.class);
    private static final int MAX_GENERATED_CHARACTERS = 4000;
    private static final int MAX_PROVIDER_RESPONSE_BYTES = 256_000;
    private static final Duration MAX_TIMEOUT = Duration.ofMinutes(5);
    private static final Pattern MODEL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    static final Set<String> PAY_TOOLS = Set.of("get_my_salary", "get_my_payslip");
    private static final Pattern AMOUNT = Pattern.compile("-?(₹|\\bRs\\.?|\\bINR)\\s?\\d[\\d,]*(\\.\\d+)?", Pattern.CASE_INSENSITIVE);
    static final String MASKED_AMOUNT = "[amount hidden]";

    private final ObjectMapper objectMapper;
    private final String provider;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final double temperature;
    private final int maxTokens;
    private final int thinkingBudget;
    private final boolean allowPayData;
    private final Duration timeout;
    private final HttpClient httpClient;

    @Autowired
    public GeminiAssistantProvider(
            ObjectMapper objectMapper,
            @Value("${app.assistant.ai.provider:ollama}") String provider,
            @Value("${app.assistant.ai.gemini.base-url:https://generativelanguage.googleapis.com}") String baseUrl,
            @Value("${app.assistant.ai.gemini.api-key:}") String apiKey,
            @Value("${app.assistant.ai.gemini.model:gemini-2.5-flash}") String model,
            @Value("${app.assistant.ai.gemini.temperature:0.2}") double temperature,
            @Value("${app.assistant.ai.gemini.max-tokens:1024}") int maxTokens,
            @Value("${app.assistant.ai.gemini.thinking-budget:0}") int thinkingBudget,
            @Value("${app.assistant.ai.gemini.allow-pay-data:false}") boolean allowPayData,
            @Value("${app.assistant.ai.gemini.timeout:60s}") Duration timeout
    ) {
        this.objectMapper = objectMapper;
        this.provider = provider;
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null ? "" : model.trim();
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.thinkingBudget = thinkingBudget;
        this.allowPayData = allowPayData;
        this.timeout = timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public boolean isConfigured() {
        if (!"gemini".equalsIgnoreCase(provider) || apiKey.isBlank() || !MODEL_NAME.matcher(model).matches()
                || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(MAX_TIMEOUT) > 0
                || maxTokens < 1 || maxTokens > 8192
                || !Double.isFinite(temperature) || temperature < 0 || temperature > 2) {
            return false;
        }
        try {
            URI uri = URI.create(baseUrl);
            boolean local = "127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost());
            // The API key travels in a header, so only HTTPS is allowed (plain HTTP only for a local test server).
            return uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || (local && "http".equalsIgnoreCase(uri.getScheme())));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    @Override
    public String providerName() {
        return "gemini";
    }

    @Override
    public ModelTurn chat(List<ModelMessage> conversation, List<ModelTool> tools) {
        if (!isConfigured()) throw new AssistantProviderException();
        try {
            JsonNode response = post(buildPayload(conversation, tools));
            return parse(response);
        } catch (IOException | InterruptedException | IllegalArgumentException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Gemini chat unavailable ({})", ex.getClass().getSimpleName());
            throw new AssistantProviderException();
        }
    }

    ObjectNode buildPayload(List<ModelMessage> conversation, List<ModelTool> tools) throws IOException {
        ObjectNode payload = objectMapper.createObjectNode();

        // Gemini takes one system instruction: the base prompt plus any per-request system notes.
        StringBuilder system = new StringBuilder(AssistantInstructions.BASE.strip());
        for (ModelMessage message : conversation) {
            if ("system".equals(message.role()) && message.content() != null && !message.content().isBlank()) {
                system.append("\n\n").append(safe(message.content()));
            }
        }
        payload.putObject("systemInstruction").putArray("parts").addObject().put("text", system.toString());

        ArrayNode contents = payload.putArray("contents");
        for (ModelMessage message : conversation) {
            switch (message.role()) {
                case "system" -> { /* already in systemInstruction */ }
                case "user" -> addText(contents, "user", message.content());
                case "assistant" -> {
                    if (!message.toolCalls().isEmpty()) {
                        ArrayNode parts = partsFor(contents, "model");
                        if (message.content() != null && !message.content().isBlank()) parts.addObject().put("text", safe(message.content()));
                        for (ToolCall call : message.toolCalls()) {
                            ObjectNode part = parts.addObject();
                            ObjectNode functionCall = part.putObject("functionCall");
                            functionCall.put("name", call.name());
                            functionCall.set("args", objectMapper.valueToTree(call.arguments() == null ? Map.of() : call.arguments()));
                            if (call.thoughtSignature() != null) part.put("thoughtSignature", call.thoughtSignature());
                        }
                    } else {
                        addText(contents, "model", message.content());
                    }
                }
                case "tool" -> {
                    ObjectNode functionResponse = partsFor(contents, "user").addObject().putObject("functionResponse");
                    functionResponse.put("name", message.toolName() == null ? "tool" : message.toolName());
                    functionResponse.putObject("response").set("result", toolResult(message.content()));
                }
                default -> addText(contents, "user", message.content());
            }
        }
        if (contents.isEmpty()) addText(contents, "user", "Hello");

        List<ModelTool> offered = tools.stream().filter(tool -> allowPayData || !PAY_TOOLS.contains(tool.name())).toList();
        if (!offered.isEmpty()) {
            ArrayNode declarations = payload.putArray("tools").addObject().putArray("functionDeclarations");
            for (ModelTool tool : offered) {
                ObjectNode declaration = declarations.addObject();
                declaration.put("name", tool.name());
                declaration.put("description", tool.description());
                // parametersJsonSchema accepts full JSON Schema (additionalProperties, format...) as the registry writes it.
                declaration.set("parametersJsonSchema", objectMapper.valueToTree(tool.parameters()));
            }
        }

        ObjectNode generation = payload.putObject("generationConfig");
        generation.put("temperature", temperature);
        generation.put("maxOutputTokens", maxTokens);
        if (thinkingBudget >= 0) generation.putObject("thinkingConfig").put("thinkingBudget", thinkingBudget);
        return payload;
    }

    ModelTurn parse(JsonNode response) throws IOException {
        JsonNode candidate = response.path("candidates").path(0);
        if (candidate.isMissingNode()) {
            log.warn("Gemini returned no answer (block reason: {})", response.path("promptFeedback").path("blockReason").asText("none"));
            throw new IOException("No candidate");
        }
        StringBuilder text = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.path("thought").asBoolean(false)) continue;
            if (part.has("functionCall")) {
                JsonNode call = part.path("functionCall");
                JsonNode args = call.path("args");
                if (!args.isMissingNode() && !args.isNull() && !args.isObject()) throw new IOException("Malformed tool arguments");
                Map<String, Object> arguments = args.isObject()
                        ? objectMapper.convertValue(args, objectMapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class))
                        : new LinkedHashMap<>();
                String signature = part.path("thoughtSignature").isTextual() ? part.path("thoughtSignature").asText() : null;
                toolCalls.add(new ToolCall(call.path("name").asText(""), arguments, signature));
            } else if (part.path("text").isTextual()) {
                text.append(part.path("text").asText());
            }
        }
        if (text.isEmpty() && toolCalls.isEmpty()) {
            log.warn("Gemini returned an empty answer (finish reason: {})", candidate.path("finishReason").asText("unknown"));
            throw new IOException("Empty answer");
        }
        if (text.length() > MAX_GENERATED_CHARACTERS || toolCalls.size() > 10) {
            throw new IOException("Model response exceeded configured bounds");
        }
        return new ModelTurn(text.toString().strip(), toolCalls);
    }

    private JsonNode post(ObjectNode payload) throws IOException, InterruptedException {
        URI endpoint = URI.create(baseUrl + "/v1beta/models/" + URLEncoder.encode(model, StandardCharsets.UTF_8) + ":generateContent");
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            response.body().close();
            if (response.statusCode() == 429) log.warn("Gemini quota or rate limit reached (HTTP 429); free-tier limits are per minute and per day");
            else log.warn("Gemini returned HTTP {}", response.statusCode());
            throw new IOException("Gemini request failed");
        }
        try (InputStream body = response.body()) {
            byte[] bytes = body.readNBytes(MAX_PROVIDER_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_PROVIDER_RESPONSE_BYTES) throw new IOException("Gemini response exceeded the configured limit");
            return objectMapper.readTree(bytes);
        }
    }

    /** Consecutive messages with the same role are merged, as Gemini expects user and model turns to alternate. */
    private ArrayNode partsFor(ArrayNode contents, String role) {
        if (!contents.isEmpty()) {
            JsonNode last = contents.get(contents.size() - 1);
            if (role.equals(last.path("role").asText())) return (ArrayNode) last.path("parts");
        }
        ObjectNode content = contents.addObject();
        content.put("role", role);
        return content.putArray("parts");
    }

    private void addText(ArrayNode contents, String role, String text) {
        if (text == null || text.isBlank()) return;
        partsFor(contents, role).addObject().put("text", safe(text));
    }

    private JsonNode toolResult(String content) {
        String value = content == null ? "" : safe(content);
        try {
            JsonNode parsed = objectMapper.readTree(value);
            if (parsed != null && (parsed.isObject() || parsed.isArray())) return parsed;
        } catch (IOException ignored) {
            // plain text result
        }
        return objectMapper.getNodeFactory().textNode(value);
    }

    /** Masks rupee amounts unless pay data may be shared with the model. */
    String safe(String text) {
        if (allowPayData || text == null) return text;
        return AMOUNT.matcher(text).replaceAll(MASKED_AMOUNT);
    }
}
