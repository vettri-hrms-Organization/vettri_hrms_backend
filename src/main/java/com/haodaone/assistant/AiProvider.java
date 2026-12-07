package com.haodaone.assistant;

import java.util.List;
import java.util.Map;

public interface AiProvider {
    boolean isConfigured();

    ModelTurn chat(List<ModelMessage> messages, List<ModelTool> tools);

    String providerName();

    record ModelMessage(String role, String content, String toolName, List<ToolCall> toolCalls) {
        /** Extra system context (date, user, style) added after the provider's own base instructions. */
        public static ModelMessage system(String content) {
            return new ModelMessage("system", content, null, List.of());
        }

        public static ModelMessage user(String content) {
            return new ModelMessage("user", content, null, List.of());
        }

        public static ModelMessage assistant(String content) {
            return new ModelMessage("assistant", content, null, List.of());
        }

        public static ModelMessage assistantToolCalls(List<ToolCall> toolCalls) {
            return new ModelMessage("assistant", "", null, List.copyOf(toolCalls));
        }

        public static ModelMessage tool(String toolName, String content) {
            return new ModelMessage("tool", content, toolName, List.of());
        }
    }

    /**
     * thoughtSignature: opaque token some providers (Gemini) attach to a tool call and require back on the next
     * request in the same turn; null for providers that do not use it.
     */
    record ToolCall(String name, Map<String, Object> arguments, String thoughtSignature) {
        public ToolCall(String name, Map<String, Object> arguments) {
            this(name, arguments, null);
        }
    }

    record ModelTurn(String content, List<ToolCall> toolCalls) {
        public ModelTurn {
            toolCalls = List.copyOf(toolCalls);
        }
    }

    record ModelTool(String name, String description, Map<String, Object> parameters) {}
}
