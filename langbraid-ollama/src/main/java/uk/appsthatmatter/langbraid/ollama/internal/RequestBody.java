// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Writes the JSON body of a chat request. */
final class RequestBody {

    private static final ObjectMapper JSON = new ObjectMapper();

    private RequestBody() {}

    static String of(OllamaSettings settings, ChatRequest request) {
        ObjectNode body = JSON.createObjectNode()
                .put("model", settings.model())
                .put("stream", true);
        if (settings.thinking() != null) {
            body.put("think", settings.thinking());
        }
        if (request.outputSchemaJson() != null) {
            body.set("format", read(request.outputSchemaJson()));
        }
        ObjectNode options = body.putObject("options")
                .put("num_ctx", settings.contextSize())
                .put("num_predict", request.maxOutputTokens());
        if (settings.temperature() != null) {
            options.put("temperature", settings.temperature());
        }
        if (settings.seed() != null) {
            options.put("seed", settings.seed());
        }
        ArrayNode messages = body.putArray("messages");
        if (!request.instructions().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.instructions());
        }
        request.messages().forEach(message -> add(messages, message));
        ArrayNode tools = body.putArray("tools");
        for (ToolSpec tool : request.tools()) {
            tools.addObject().put("type", "function").putObject("function")
                    .put("name", tool.name())
                    .put("description", tool.description())
                    .set("parameters", read(tool.inputSchemaJson()));
        }
        return body.toString();
    }

    /** Ollama has one message per tool result, and keeps reasoning as plain text. */
    private static void add(ArrayNode messages, Message message) {
        if (message.role() == Message.Role.TOOL) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolResult result) {
                    messages.addObject()
                            .put("role", "tool")
                            .put("tool_name", result.toolName())
                            .put("tool_call_id", result.callId())
                            .put("content", result.content());
                }
            }
            return;
        }
        boolean assistant = message.role() == Message.Role.ASSISTANT;
        ObjectNode out = messages.addObject()
                .put("role", assistant ? "assistant" : "user")
                .put("content", message.text());
        StringBuilder thinking = new StringBuilder();
        for (Part part : message.parts()) {
            switch (part) {
                case Part.Reasoning reasoning -> thinking.append(reasoning.text());
                case Part.ToolCall call -> {
                    ObjectNode sent = out.withArray("tool_calls").addObject().put("id", call.id());
                    sent.putObject("function")
                            .put("name", call.name())
                            .set("arguments", read(call.argumentsJson()));
                }
                default -> {
                    // Text is already in content, and other parts mean nothing to Ollama.
                }
            }
        }
        if (!thinking.isEmpty()) {
            out.put("thinking", thinking.toString());
        }
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
