// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Writes the JSON body of a Chat Completions request. */
final class RequestBody {

    private static final ObjectMapper JSON = new ObjectMapper();

    private RequestBody() {}

    static String of(Settings settings, ChatRequest request) {
        ObjectNode body = JSON.createObjectNode()
                .put("model", settings.model())
                .put("stream", true)
                .put("max_tokens", request.maxOutputTokens());
        body.putObject("stream_options").put("include_usage", true);
        if (settings.temperature() != null) {
            body.put("temperature", settings.temperature());
        }
        if (settings.seed() != null) {
            body.put("seed", settings.seed());
        }
        if (request.outputSchemaJson() != null) {
            // Not strict, because LangBraid's optional fields are not required. LangBraid checks
            // the answer against the schema instead.
            body.putObject("response_format")
                    .put("type", "json_schema")
                    .putObject("json_schema")
                    .put("name", "output")
                    .put("strict", false)
                    .set("schema", read(request.outputSchemaJson()));
        }
        ArrayNode messages = body.putArray("messages");
        if (!request.instructions().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.instructions());
        }
        request.messages().forEach(message -> add(messages, message));
        if (!request.tools().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSpec tool : request.tools()) {
                tools.addObject().put("type", "function").putObject("function")
                        .put("name", tool.name())
                        .put("description", tool.description())
                        .set("parameters", read(tool.inputSchemaJson()));
            }
        }
        return body.toString();
    }

    /**
     * There is one message per tool result. Reasoning is not sent back, because providers
     * differ in whether they accept it.
     */
    private static void add(ArrayNode messages, Message message) {
        switch (message.role()) {
            case USER -> messages.addObject().put("role", "user").put("content", message.text());
            case TOOL -> {
                for (Part part : message.parts()) {
                    if (part instanceof Part.ToolResult result) {
                        messages.addObject()
                                .put("role", "tool")
                                .put("tool_call_id", result.callId())
                                .put("content", result.content());
                    }
                }
            }
            case ASSISTANT -> {
                ObjectNode out = messages.addObject().put("role", "assistant");
                if (message.text().isEmpty()) {
                    out.putNull("content");
                } else {
                    out.put("content", message.text());
                }
                for (Part.ToolCall call : message.toolCalls()) {
                    out.withArray("tool_calls").addObject()
                            .put("id", call.id())
                            .put("type", "function")
                            .putObject("function")
                            .put("name", call.name())
                            .put("arguments", call.argumentsJson());
                }
            }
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
