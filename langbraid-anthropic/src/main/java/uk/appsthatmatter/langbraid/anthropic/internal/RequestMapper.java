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
import com.anthropic.models.messages.SystemMessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
    private static final String TOOL_ADDITIONS_BETA = "inline-tools-2026-09-15";
    private static final List<String> NOT_COUNTED = List.of("max_tokens", "fallbacks");

    private RequestMapper() {}

    /**
     * @throws IllegalArgumentException if the request contains JSON that cannot be read, or tools
     *     added during the conversation that the settings don't allow or Claude wouldn't accept
     */
    static MessageCreateParams params(RequestSettings settings, ChatRequest request) {
        boolean addsTools = !request.toolAdditions().isEmpty();
        if (addsTools && !settings.toolAdditions()) {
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
        List<String> betas = new ArrayList<>();
        if (settings.refusalFallback()) {
            betas.add(FALLBACK_BETA);
        }
        if (settings.asksForFallback(addsTools)) {
            params.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
        }
        if (addsTools) {
            if (betas.isEmpty()) {
                // Earlier requests had no beta header of their own, so the client's applied.
                betas.addAll(settings.clientBetas());
            }
            betas.add(TOOL_ADDITIONS_BETA);
        }
        if (!betas.isEmpty()) {
            params.putAdditionalHeader("anthropic-beta", String.join(",", betas));
        }
        request.tools().forEach(tool -> params.addTool(tool(tool)));
        List<Message> messages = request.messages();
        int added = 0;
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            List<ContentBlockParam> blocks = new ArrayList<>();
            for (Part part : message.parts()) {
                block(part).ifPresent(blocks::add);
            }
            params.addMessage(message.role() == Message.Role.ASSISTANT
                    ? MessageParam.ofAssistantOfContentBlockParams(blocks)
                    : MessageParam.ofUserOfContentBlockParams(blocks));
            if (isPlaceForAdditions(messages, i)) {
                List<ToolSpec> tools = new ArrayList<>();
                while (added < request.toolAdditions().size()
                        && request.toolAdditions().get(added).afterMessage() <= i + 1) {
                    tools.addAll(request.toolAdditions().get(added++).tools());
                }
                if (!tools.isEmpty()) {
                    params.addMessage(addition(tools));
                }
            }
        }
        if (added < request.toolAdditions().size()) {
            throw new IllegalArgumentException(
                    "tools can't be added after an answer without a message that follows it");
        }
        return params.build();
    }

    /**
     * Whether Claude accepts added tools after this message: only right after the user's side of
     * the conversation, which includes tool results, and right before an answer or at the end.
     * An addition anywhere else waits for the next such place. The model writes nothing in
     * between, so it has the tools for the same answers.
     */
    private static boolean isPlaceForAdditions(List<Message> messages, int index) {
        return messages.get(index).role() != Message.Role.ASSISTANT
                && (index + 1 == messages.size()
                        || messages.get(index + 1).role() == Message.Role.ASSISTANT);
    }

    /**
     * All tools for one place, because Claude wants an answer or the end after a system message,
     * not another one. The SDK has types for this only in its beta API, so it is written as JSON.
     */
    @SuppressWarnings("unchecked") // The SDK's JsonValue is a JsonField of any type.
    private static SystemMessageParam addition(List<ToolSpec> tools) {
        ArrayNode content = JSON.createArrayNode();
        for (ToolSpec spec : tools) {
            content.addObject()
                    .put("type", "tool_addition")
                    .putObject("tool")
                    .put("type", "tool_definition")
                    .set("definition", JSON.valueToTree(tool(spec)));
        }
        return SystemMessageParam.builder().content(JsonValue.fromJsonNode(content)).build();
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
