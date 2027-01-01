// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.genai.JsonSerializable;
import com.google.genai.types.Content;
import com.google.genai.types.CountTokensConfig;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerationConfig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Converts a LangBraid request to the SDK's contents and configuration. */
final class RequestBody {

    /** Gemini 3 and later refuse a call without a signature. */
    private static final Pattern NEEDS_SIGNATURES = Pattern.compile("gemini-([3-9]|\\d{2})");
    /**
     * What Google documents for calls that have no signature of their own. Signatures are bytes,
     * which JSON has in Base64.
     */
    private static final String NO_SIGNATURE = Base64.getEncoder().encodeToString(
            "skip_thought_signature_validator".getBytes(StandardCharsets.US_ASCII));

    private static final ObjectMapper JSON = new ObjectMapper();

    private RequestBody() {}

    /** @throws IllegalArgumentException if the request contains JSON that cannot be read */
    static List<Content> contents(Settings settings, ChatRequest request) {
        List<Content> contents = new ArrayList<>();
        boolean needsSignatures = NEEDS_SIGNATURES.matcher(settings.model()).find();
        int turn = lastInput(request.messages());
        for (int i = 0; i < request.messages().size(); i++) {
            Message message = request.messages().get(i);
            ObjectNode content = JSON.createObjectNode()
                    .put("role", message.role() == Message.Role.ASSISTANT ? "model" : "user");
            ArrayNode parts = content.putArray("parts");
            message.parts().forEach(part -> add(parts, part));
            if (needsSignatures && i > turn) {
                addMissingSignature(parts);
            }
            if (!parts.isEmpty()) {
                contents.add(JsonSerializable.fromJsonNode(content, Content.class));
            }
        }
        return contents;
    }

    private static int lastInput(List<Message> messages) {
        int last = messages.size() - 1;
        while (last >= 0 && messages.get(last).role() != Message.Role.USER) {
            last--;
        }
        return last;
    }

    /**
     * Gemini checks that the first call of each step since the latest input has a signature. One
     * that another model made has none, and neither has one that was kept after the older part of
     * the conversation was summarised.
     */
    private static void addMissingSignature(ArrayNode parts) {
        for (JsonNode part : parts) {
            if (part.has("functionCall")) {
                if (!part.has("thoughtSignature")) {
                    ((ObjectNode) part).put("thoughtSignature", NO_SIGNATURE);
                }
                return;
            }
        }
    }

    /**
     * @throws IllegalArgumentException if the request contains JSON that cannot be read, or
     *     tools added during the conversation
     */
    static GenerateContentConfig config(Settings settings, ChatRequest request) {
        if (!request.toolAdditions().isEmpty()) {
            throw new IllegalArgumentException(
                    "it doesn't support tools added during a conversation");
        }
        ObjectNode config = JSON.createObjectNode()
                .put("maxOutputTokens", request.maxOutputTokens());
        // The SDK's own retries are turned off, because LangBraid retries and records each
        // attempt. This is set on every request, so it also applies to a client the
        // application supplied.
        config.putObject("httpOptions").putObject("retryOptions").put("attempts", 1);
        // Tools are run by LangBraid, never by the SDK.
        config.putObject("automaticFunctionCalling").put("disable", true);
        if (!request.instructions().isBlank()) {
            config.putObject("systemInstruction")
                    .putArray("parts").addObject().put("text", request.instructions());
        }
        if (settings.temperature() != null) {
            config.put("temperature", settings.temperature());
        }
        if (settings.thoughts() || settings.thinkingLevel() != null) {
            ObjectNode thinking = config.putObject("thinkingConfig");
            if (settings.thoughts()) {
                thinking.put("includeThoughts", true);
            }
            if (settings.thinkingLevel() != null) {
                thinking.put("thinkingLevel", settings.thinkingLevel());
            }
        }
        if (request.outputSchemaJson() != null) {
            config.put("responseMimeType", "application/json")
                    .set("responseJsonSchema", read(request.outputSchemaJson()));
        }
        if (!request.tools().isEmpty()) {
            ArrayNode declarations = config.putArray("tools").addObject()
                    .putArray("functionDeclarations");
            for (ToolSpec tool : request.tools()) {
                declarations.addObject()
                        .put("name", tool.name())
                        .put("description", tool.description())
                        .set("parametersJsonSchema", read(tool.inputSchemaJson()));
            }
        }
        return JsonSerializable.fromJsonNode(config, GenerateContentConfig.class);
    }

    /** The parts of a request's configuration that use input tokens, to count them. */
    static CountTokensConfig countConfig(GenerateContentConfig config) {
        CountTokensConfig.Builder count = CountTokensConfig.builder();
        config.httpOptions().ifPresent(count::httpOptions);
        config.systemInstruction().ifPresent(count::systemInstruction);
        config.tools().ifPresent(count::tools);
        config.responseJsonSchema().ifPresent(schema -> count.generationConfig(
                GenerationConfig.builder()
                        .responseMimeType("application/json")
                        .responseJsonSchema(schema)
                        .build()));
        return count.build();
    }

    /**
     * Gemini's own parts are sent back exactly as they were received, with their thought
     * signatures. Content from other providers is sent only if it has a provider-neutral
     * meaning.
     */
    private static void add(ArrayNode parts, Part part) {
        ProviderData data = part.providerData();
        if (data != null && data.provider().equals(Settings.PROVIDER)) {
            parts.add(read(data.json()));
            return;
        }
        switch (part) {
            case Part.Text text -> parts.addObject().put("text", text.text());
            case Part.ToolCall call -> parts.addObject().putObject("functionCall")
                    .put("id", call.id())
                    .put("name", call.name())
                    .set("args", read(call.argumentsJson()));
            case Part.ToolResult result -> parts.addObject().putObject("functionResponse")
                    .put("id", result.callId())
                    .put("name", result.toolName())
                    .putObject("response")
                    .put(result.error() ? "error" : "output", result.content());
            default -> {
                // Reasoning and opaque content from other providers mean nothing here.
            }
        }
    }

    static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
