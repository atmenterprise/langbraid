// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.MessageCountTokensParams;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Converts a LangBraid request to the SDK's parameters. */
final class RequestMapper {

    private static final ObjectMapper JSON = ObjectMappers.jsonMapper();
    private static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";
    private static final List<String> NOT_COUNTED = List.of("max_tokens", "fallbacks");

    private RequestMapper() {}

    /**
     * @throws IllegalArgumentException if the request contains JSON that cannot be read, or tools
     *     added during the conversation
     */
    static MessageCreateParams params(RequestSettings settings, ChatRequest request) {
        if (!request.toolAdditions().isEmpty()) {
            throw new IllegalArgumentException(
                    "tools added during a conversation are not supported");
        }
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(settings.model())
                .maxTokens(request.maxOutputTokens())
                .thinking(ThinkingConfigAdaptive.builder()
                        .display(settings.summarizeReasoning()
                                ? ThinkingConfigAdaptive.Display.SUMMARIZED
                                : ThinkingConfigAdaptive.Display.OMITTED)
                        .build())
                .outputConfig(outputConfig(settings, request));
        if (!request.instructions().isBlank()) {
            params.system(request.instructions());
        }
        if (settings.promptCaching()) {
            params.cacheControl(CacheControlEphemeral.builder().build());
        }
        if (settings.refusalFallback()) {
            params.putAdditionalHeader("anthropic-beta", FALLBACK_BETA);
            params.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
        }
        request.tools().forEach(tool -> params.addTool(tool(tool)));
        for (Message message : request.messages()) {
            List<ContentBlockParam> blocks = new ArrayList<>();
            for (Part part : message.parts()) {
                block(part).ifPresent(blocks::add);
            }
            params.addMessage(message.role() == Message.Role.ASSISTANT
                    ? MessageParam.ofAssistantOfContentBlockParams(blocks)
                    : MessageParam.ofUserOfContentBlockParams(blocks));
        }
        return params.build();
    }

    /**
     * What {@link #params} would send, without the fields that token counting rejects. The beta
     * header stays, because Claude reads the {@code fallback} blocks of earlier answers only
     * with it.
     *
     * @throws IllegalArgumentException as {@link #params} does
     */
    static MessageCountTokensParams countParams(RequestSettings settings, ChatRequest request) {
        MessageCreateParams params = params(settings, request);
        ObjectNode body = JSON.valueToTree(params._body());
        body.remove(NOT_COUNTED);
        try {
            return MessageCountTokensParams.builder()
                    .body(JSON.treeToValue(body, MessageCountTokensParams.Body.class))
                    .additionalHeaders(params._additionalHeaders())
                    .build();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e.getOriginalMessage(), e);
        }
    }

    private static OutputConfig outputConfig(RequestSettings settings, ChatRequest request) {
        OutputConfig.Builder config =
                OutputConfig.builder().effort(OutputConfig.Effort.of(effortName(settings)));
        if (request.outputSchemaJson() != null) {
            JsonOutputFormat.Schema.Builder schema = JsonOutputFormat.Schema.builder();
            read(request.outputSchemaJson()).properties().forEach(
                    field -> schema.putAdditionalProperty(
                            field.getKey(), JsonValue.fromJsonNode(field.getValue())));
            config.format(JsonOutputFormat.builder().schema(schema.build()).build());
        }
        return config.build();
    }

    private static String effortName(RequestSettings settings) {
        return settings.effort().toLowerCase(Locale.ROOT);
    }

    private static Tool tool(ToolSpec spec) {
        Tool.InputSchema.Builder input = Tool.InputSchema.builder();
        read(spec.inputSchemaJson()).properties().forEach(field -> {
            if (!field.getKey().equals("type")) {
                input.putAdditionalProperty(
                        field.getKey(), JsonValue.fromJsonNode(field.getValue()));
            }
        });
        return Tool.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(input.build())
                // Streams large arguments as they are written. LangBraid checks them against
                // the schema before a tool runs, as this requires.
                .eagerInputStreaming(true)
                .build();
    }

    /**
     * Claude's own content is sent back exactly as it was received. Content from other
     * providers is sent only if it has a provider-neutral meaning.
     */
    private static Optional<ContentBlockParam> block(Part part) {
        ProviderData data = part.providerData();
        if (data != null && data.provider().equals(RequestSettings.PROVIDER)) {
            return Optional.of(readValue(data.json(), ContentBlockParam.class));
        }
        return switch (part) {
            case Part.Text text -> Optional.of(ContentBlockParam.ofText(
                    TextBlockParam.builder().text(text.text()).build()));
            case Part.ToolCall call -> Optional.of(ContentBlockParam.ofToolUse(
                    ToolUseBlockParam.builder()
                            .id(call.id())
                            .name(call.name())
                            .input(readValue(call.argumentsJson(), ToolUseBlockParam.Input.class))
                            .build()));
            case Part.ToolResult result -> Optional.of(ContentBlockParam.ofToolResult(
                    ToolResultBlockParam.builder()
                            .toolUseId(result.callId())
                            .content(result.content())
                            .isError(result.error())
                            .build()));
            case Part.Reasoning reasoning -> Optional.empty();
            case Part.Opaque opaque -> Optional.empty();
        };
    }

    private static JsonNode read(String json) {
        return readValue(json, JsonNode.class);
    }

    private static <T> T readValue(String json, Class<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid JSON: " + e.getOriginalMessage(), e);
        }
    }
}
