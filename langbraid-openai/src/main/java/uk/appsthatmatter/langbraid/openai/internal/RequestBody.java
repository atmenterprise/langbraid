// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.inputtokens.InputTokenCountParams;
import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Writes a Responses API request.
 *
 * <p>Nothing is stored at OpenAI ({@code store: false}), so every call sends the whole
 * conversation. Reasoning is kept between calls by sending back its encrypted content.
 */
final class RequestBody {

    private static final ObjectMapper JSON = ObjectMappers.jsonMapper();

    private static final List<String> NOT_COUNTED =
            List.of("store", "max_output_tokens", "temperature", "include");

    private RequestBody() {}

    /**
     * @throws IllegalArgumentException if the request contains JSON that cannot be read, or tools
     *     added during the conversation that the settings don't allow
     */
    static ResponseCreateParams params(Settings settings, ChatRequest request) {
        try {
            return ResponseCreateParams.builder()
                    .body(JSON.treeToValue(json(settings, request), ResponseCreateParams.Body.class))
                    .build();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e.getOriginalMessage(), e);
        }
    }

    /**
     * What {@link #params} would send, without the fields that token counting doesn't have.
     *
     * @throws IllegalArgumentException as {@link #params} does
     */
    static InputTokenCountParams countParams(Settings settings, ChatRequest request) {
        ObjectNode body = json(settings, request);
        body.remove(NOT_COUNTED);
        try {
            return InputTokenCountParams.builder()
                    .body(JSON.treeToValue(body, InputTokenCountParams.Body.class))
                    .build();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e.getOriginalMessage(), e);
        }
    }

    static ObjectNode json(Settings settings, ChatRequest request) {
        if (!request.toolAdditions().isEmpty() && !settings.toolAdditions()) {
            throw new IllegalArgumentException(
                    "tools added during a conversation are not supported");
        }
        ObjectNode body = JSON.createObjectNode()
                .put("model", settings.model())
                .put("store", false)
                .put("max_output_tokens", request.maxOutputTokens());
        if (!request.instructions().isBlank()) {
            body.put("instructions", request.instructions());
        }
        if (settings.temperature() != null) {
            body.put("temperature", settings.temperature());
        }
        if (settings.reasoning()) {
            ObjectNode reasoning = body.putObject("reasoning").put("summary", "auto");
            if (settings.effort() != null) {
                reasoning.put("effort", settings.effort());
            }
            body.putArray("include").add("reasoning.encrypted_content");
        }
        if (request.outputSchemaJson() != null) {
            // Not strict: strict schemas must require every field, and LangBraid's optional
            // fields are not required. LangBraid checks the answer against the schema instead.
            body.putObject("text").putObject("format")
                    .put("type", "json_schema")
                    .put("name", "output")
                    .put("strict", false)
                    .set("schema", read(request.outputSchemaJson()));
        }
        if (!request.tools().isEmpty()) {
            add(body.putArray("tools"), request.tools());
        }
        ArrayNode input = body.putArray("input");
        int added = 0;
        for (int i = 0; i < request.messages().size(); i++) {
            add(input, request.messages().get(i));
            while (added < request.toolAdditions().size()
                    && request.toolAdditions().get(added).afterMessage() == i + 1) {
                ToolAddition addition = request.toolAdditions().get(added++);
                add(input.addObject().put("type", "additional_tools").put("role", "developer")
                        .putArray("tools"), addition.tools());
            }
        }
        return body;
    }

    private static void add(ArrayNode array, List<ToolSpec> tools) {
        for (ToolSpec tool : tools) {
            array.addObject()
                    .put("type", "function")
                    .put("name", tool.name())
                    .put("description", tool.description())
                    .put("strict", false)
                    .set("parameters", read(tool.inputSchemaJson()));
        }
    }

    private static void add(ArrayNode input, Message message) {
        switch (message.role()) {
            case USER -> {
                ArrayNode content = input.addObject()
                        .put("type", "message").put("role", "user").putArray("content");
                for (Part part : message.parts()) {
                    if (part instanceof Part.Text text) {
                        content.addObject().put("type", "input_text").put("text", text.text());
                    }
                }
            }
            case TOOL -> {
                for (Part part : message.parts()) {
                    if (part instanceof Part.ToolResult result) {
                        input.addObject()
                                .put("type", "function_call_output")
                                .put("call_id", result.callId())
                                .put("output", result.content());
                    }
                }
            }
            case ASSISTANT -> message.parts().forEach(part -> addAssistant(input, part));
        }
    }

    /**
     * OpenAI's own output items are sent back exactly as they were received. Content from other
     * providers is sent only if it has a provider-neutral meaning.
     */
    private static void addAssistant(ArrayNode input, Part part) {
        ProviderData data = part.providerData();
        if (data != null && data.provider().equals(Settings.PROVIDER)) {
            input.add(read(data.json()));
            return;
        }
        switch (part) {
            case Part.Text text -> input.addObject()
                    .put("type", "message").put("role", "assistant")
                    .putArray("content").addObject()
                    .put("type", "output_text").put("text", text.text());
            case Part.ToolCall call -> input.addObject()
                    .put("type", "function_call")
                    .put("call_id", call.id())
                    .put("name", call.name())
                    .put("arguments", call.argumentsJson());
            default -> {
                // Reasoning and opaque content from other providers mean nothing here.
            }
        }
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
