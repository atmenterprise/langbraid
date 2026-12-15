package uk.appsthatmatter.langbraid.spikes;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Throwaway: Claude through the official SDK. */
final class ClaudeSpike implements ChatModel {

    static final String PROVIDER = "anthropic";
    private static final ObjectMapper JSON = ObjectMappers.jsonMapper();

    private final AnthropicClient client;
    private final String model;

    ClaudeSpike(AnthropicClient client, String model) {
        this.client = client;
        this.model = model;
    }

    static ClaudeSpike fromEnv(String model) {
        return new ClaudeSpike(
                AnthropicOkHttpClient.builder().fromEnv().maxRetries(0).build(), model);
    }

    @Override
    public ModelInfo info() {
        return new ModelInfo(PROVIDER, model, Set.of(ModelInfo.Capability.TOOLS));
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        MessageAccumulator accumulator = MessageAccumulator.create();
        try (StreamResponse<RawMessageStreamEvent> events =
                client.messages().createStreaming(params(request))) {
            events.stream().forEach(event -> {
                accumulator.accumulate(event);
                event.contentBlockDelta().ifPresent(block -> {
                    block.delta().text().ifPresent(
                            d -> onDelta.accept(new ChatDelta.Text(d.text())));
                    block.delta().thinking().ifPresent(
                            d -> onDelta.accept(new ChatDelta.Reasoning(d.thinking())));
                });
            });
            return response(accumulator.message());
        } catch (AnthropicServiceException e) {
            int status = e.statusCode();
            throw new ModelException(
                    "Claude returned " + status, status == 408 || status == 429 || status >= 500, e);
        } catch (AnthropicIoException e) {
            throw new ModelException("Could not reach Claude", true, e);
        } catch (AnthropicException | JsonProcessingException e) {
            throw new ModelException("Could not read Claude's response", false, e);
        }
    }

    private MessageCreateParams params(ChatRequest request) throws JsonProcessingException {
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(request.maxOutputTokens())
                .system(request.instructions())
                .thinking(ThinkingConfigAdaptive.builder()
                        .display(ThinkingConfigAdaptive.Display.SUMMARIZED)
                        .build());
        for (ToolSpec tool : request.tools()) {
            params.addTool(tool(tool));
        }
        for (Message message : request.messages()) {
            List<ContentBlockParam> blocks = new ArrayList<>();
            for (Part part : message.parts()) {
                ContentBlockParam block = block(part);
                if (block != null) {
                    blocks.add(block);
                }
            }
            params.addMessage(message.role() == Message.Role.ASSISTANT
                    ? MessageParam.ofAssistantOfContentBlockParams(blocks)
                    : MessageParam.ofUserOfContentBlockParams(blocks));
        }
        return params.build();
    }

    private static Tool tool(ToolSpec spec) throws JsonProcessingException {
        JsonNode schema = JSON.readTree(spec.inputSchemaJson());
        Tool.InputSchema.Builder input = Tool.InputSchema.builder();
        schema.properties().forEach(field -> {
            if (!field.getKey().equals("type")) {
                input.putAdditionalProperty(
                        field.getKey(), JsonValue.fromJsonNode(field.getValue()));
            }
        });
        return Tool.builder()
                .name(spec.name())
                .description(spec.description())
                .inputSchema(input.build())
                .eagerInputStreaming(true)
                .build();
    }

    private static ContentBlockParam block(Part part) throws JsonProcessingException {
        ProviderData data = part.providerData();
        if (data != null && data.provider().equals(PROVIDER)) {
            return JSON.readValue(data.json(), ContentBlockParam.class);
        }
        return switch (part) {
            case Part.Text text ->
                    ContentBlockParam.ofText(TextBlockParam.builder().text(text.text()).build());
            case Part.ToolCall call -> ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                    .id(call.id())
                    .name(call.name())
                    .input(JSON.readValue(call.argumentsJson(), ToolUseBlockParam.Input.class))
                    .build());
            case Part.ToolResult result ->
                    ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                            .toolUseId(result.callId())
                            .content(result.content())
                            .isError(result.error())
                            .build());
            case Part.Reasoning reasoning -> null;
            case Part.Opaque opaque -> null;
        };
    }

    private static ChatResponse response(com.anthropic.models.messages.Message message)
            throws JsonProcessingException {
        List<Part> parts = new ArrayList<>();
        for (ContentBlock block : message.content()) {
            ProviderData data =
                    new ProviderData(PROVIDER, JSON.writeValueAsString(block.toParam()));
            if (block.isText()) {
                parts.add(new Part.Text(block.asText().text(), data));
            } else if (block.isThinking()) {
                parts.add(new Part.Reasoning(block.asThinking().thinking(), data));
            } else if (block.isToolUse()) {
                var use = block.asToolUse();
                parts.add(new Part.ToolCall(
                        use.id(), use.name(), JSON.writeValueAsString(use._input()), data));
            } else {
                parts.add(new Part.Opaque(data));
            }
        }
        String reason = message.stopReason().map(Object::toString).orElse("");
        StopReason stop = switch (reason) {
            case "end_turn", "stop_sequence" -> StopReason.COMPLETE;
            case "tool_use" -> StopReason.TOOL_CALLS;
            case "max_tokens" -> StopReason.MAX_TOKENS;
            case "refusal" -> StopReason.REFUSED;
            default -> StopReason.OTHER;
        };
        var usage = message.usage();
        long input = usage.inputTokens()
                + usage.cacheReadInputTokens().orElse(0L)
                + usage.cacheCreationInputTokens().orElse(0L);
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, parts),
                stop,
                new Usage(input, usage.outputTokens()),
                message.model().toString());
    }
}
