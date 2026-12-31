// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Reads the events of a streamed Responses API call. */
final class ResponseReader {

    /** Error codes in a failed response that mean the same request may succeed later. */
    private static final List<String> TEMPORARY =
            List.of("server_error", "rate_limit_exceeded", "server_is_overloaded");

    private JsonNode last;

    /** Passes on deltas, and remembers the final response when it arrives. */
    void accept(JsonNode event, Consumer<ChatDelta> onDelta) throws ModelException {
        switch (event.path("type").asText()) {
            case "response.output_text.delta" ->
                    onDelta.accept(new ChatDelta.Text(event.path("delta").asText()));
            case "response.reasoning_summary_text.delta" ->
                    onDelta.accept(new ChatDelta.Reasoning(event.path("delta").asText()));
            case "response.reasoning_summary_part.added" -> {
                if (event.path("summary_index").asInt() > 0) {
                    onDelta.accept(new ChatDelta.Reasoning(SUMMARY_SEPARATOR));
                }
            }
            case "response.completed", "response.incomplete" -> last = event.path("response");
            case "response.failed" -> throw failed(event.path("response").path("error"));
            case "error" -> throw failed(event);
            default -> {
                // Other events repeat what the deltas and the final response contain.
            }
        }
    }

    boolean finished() {
        return last != null;
    }

    ChatResponse response() throws ModelException {
        if (last == null) {
            throw new ModelException("OpenAI's response ended early", true, null);
        }
        List<Part> parts = new ArrayList<>();
        boolean refused = false;
        for (JsonNode item : last.path("output")) {
            Part part = part(item);
            parts.add(part);
            refused |= isRefusal(item);
        }
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, parts),
                stopReason(parts, refused),
                usage(last.path("usage")),
                last.path("model").asText());
    }

    /** OpenAI counts cached tokens as part of the input, as LangBraid does. */
    private static Usage usage(JsonNode usage) {
        JsonNode input = usage.path("input_tokens_details");
        return new Usage(usage.path("input_tokens").asLong(), usage.path("output_tokens").asLong(),
                input.path("cached_tokens").asLong(), input.path("cache_write_tokens").asLong());
    }

    private static final String SUMMARY_SEPARATOR = "\n\n";

    private static Part part(JsonNode item) {
        ProviderData data = new ProviderData(Settings.PROVIDER, item.toString());
        return switch (item.path("type").asText()) {
            case "message" -> new Part.Text(messageText(item), data);
            case "reasoning" -> {
                List<String> summaries = new ArrayList<>();
                item.path("summary").forEach(s -> summaries.add(s.path("text").asText()));
                yield new Part.Reasoning(String.join(SUMMARY_SEPARATOR, summaries), data);
            }
            case "function_call" -> new Part.ToolCall(item.path("call_id").asText(),
                    item.path("name").asText(), item.path("arguments").asText(), data);
            default -> new Part.Opaque(data);
        };
    }

    /** The answer, or the reason given for refusing. */
    private static String messageText(JsonNode item) {
        StringBuilder text = new StringBuilder();
        for (JsonNode content : item.path("content")) {
            switch (content.path("type").asText()) {
                case "output_text" -> text.append(content.path("text").asText());
                case "refusal" -> text.append(content.path("refusal").asText());
                default -> { }
            }
        }
        return text.toString();
    }

    private static boolean isRefusal(JsonNode item) {
        for (JsonNode content : item.path("content")) {
            if (content.path("type").asText().equals("refusal")) {
                return true;
            }
        }
        return false;
    }

    private StopReason stopReason(List<Part> parts, boolean refused) {
        if (last.path("status").asText().equals("incomplete")) {
            return switch (last.path("incomplete_details").path("reason").asText()) {
                case "max_output_tokens" -> StopReason.MAX_TOKENS;
                case "content_filter" -> StopReason.REFUSED;
                default -> StopReason.OTHER;
            };
        }
        if (refused) {
            return StopReason.REFUSED;
        }
        boolean calls = parts.stream().anyMatch(Part.ToolCall.class::isInstance);
        return calls ? StopReason.TOOL_CALLS : StopReason.COMPLETE;
    }

    private static ModelException failed(JsonNode error) {
        String code = error.path("code").asText("");
        String message = error.path("message").asText("no details");
        return new ModelException("OpenAI reported an error: " + message
                + (code.isEmpty() ? "" : " (" + code + ")"), TEMPORARY.contains(code), null);
    }
}
