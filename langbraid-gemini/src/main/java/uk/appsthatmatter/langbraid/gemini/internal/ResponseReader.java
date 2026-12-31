// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * Reads Gemini's streamed chunks.
 *
 * <p>Each chunk holds new parts. Consecutive text is joined into one part, and a thought
 * signature that arrives on its own is attached to the part before it, so that the parts sent
 * back to Gemini carry their signatures in the right place.
 */
final class ResponseReader {

    private static final Set<String> BLOCKED = Set.of("SAFETY", "RECITATION", "BLOCKLIST",
            "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT");

    private final String model;
    private final int messageCount;
    private final List<ObjectNode> parts = new ArrayList<>();
    private JsonNode last;
    private String finishReason = "";
    private int calls;

    /** @param messageCount the number of messages in the request, used to name tool calls */
    ResponseReader(String model, int messageCount) {
        this.model = model;
        this.messageCount = messageCount;
    }

    void accept(JsonNode chunk, Consumer<ChatDelta> onDelta) {
        last = chunk;
        JsonNode candidate = chunk.path("candidates").path(0);
        for (JsonNode part : candidate.path("content").path("parts")) {
            add((ObjectNode) part.deepCopy(), onDelta);
        }
        String reason = candidate.path("finishReason").asText("");
        if (!reason.isEmpty()) {
            finishReason = reason;
        }
    }

    ChatResponse response() {
        if (last == null || (finishReason.isEmpty() && blockReason().isEmpty())) {
            throw new IncompleteStreamException();
        }
        List<Part> result = new ArrayList<>();
        for (ObjectNode part : parts) {
            result.add(part(part));
        }
        return new ChatResponse(new Message(Message.Role.ASSISTANT, result), stopReason(result),
                usage(last.path("usageMetadata")), last.path("modelVersion").asText(model));
    }

    private void add(ObjectNode part, Consumer<ChatDelta> onDelta) {
        if (part.has("functionCall")) {
            ObjectNode call = (ObjectNode) part.get("functionCall");
            if (call.path("id").asText("").isEmpty()) {
                // Same every time, so that recorded requests can be replayed.
                call.put("id", "call_" + messageCount + "_" + calls);
            }
            calls++;
            parts.add(part);
            return;
        }
        if (!part.has("text")) {
            if (isSignatureOnly(part) && !parts.isEmpty() && !parts.getLast().has("thoughtSignature")) {
                parts.getLast().set("thoughtSignature", part.get("thoughtSignature"));
            } else {
                parts.add(part);
            }
            return;
        }
        String text = part.path("text").asText();
        boolean thought = part.path("thought").asBoolean();
        if (!text.isEmpty()) {
            onDelta.accept(thought ? new ChatDelta.Reasoning(text) : new ChatDelta.Text(text));
        }
        ObjectNode previous = parts.isEmpty() ? null : parts.getLast();
        boolean joins = previous != null && previous.has("text")
                && previous.path("thought").asBoolean() == thought
                && !previous.has("thoughtSignature");
        if (!joins) {
            parts.add(part);
            return;
        }
        previous.put("text", previous.path("text").asText() + text);
        if (part.has("thoughtSignature")) {
            previous.set("thoughtSignature", part.get("thoughtSignature"));
        }
    }

    private static boolean isSignatureOnly(ObjectNode part) {
        return part.size() == 1 && part.has("thoughtSignature");
    }

    private static Part part(ObjectNode part) {
        ProviderData data = new ProviderData(Settings.PROVIDER, part.toString());
        if (part.has("functionCall")) {
            JsonNode call = part.get("functionCall");
            JsonNode args = call.path("args");
            return new Part.ToolCall(call.path("id").asText(), call.path("name").asText(),
                    args.isObject() ? args.toString() : "{}", data);
        }
        if (part.has("text")) {
            String text = part.get("text").asText();
            return part.path("thought").asBoolean()
                    ? new Part.Reasoning(text, data)
                    : new Part.Text(text, data);
        }
        return new Part.Opaque(data);
    }

    private StopReason stopReason(List<Part> result) {
        if (!blockReason().isEmpty() || BLOCKED.contains(finishReason)) {
            return StopReason.REFUSED;
        }
        if (finishReason.equals("MAX_TOKENS")) {
            return StopReason.MAX_TOKENS;
        }
        // Gemini says STOP even when the model asks for tools.
        if (result.stream().anyMatch(Part.ToolCall.class::isInstance)) {
            return finishReason.equals("STOP") ? StopReason.TOOL_CALLS : StopReason.OTHER;
        }
        return finishReason.equals("STOP") ? StopReason.COMPLETE : StopReason.OTHER;
    }

    /** Why Gemini refused to read the prompt, or an empty string. */
    private String blockReason() {
        return last.path("promptFeedback").path("blockReason").asText("");
    }

    /**
     * Output includes thinking, which Gemini counts separately. The prompt count already
     * includes cached tokens.
     */
    private static Usage usage(JsonNode usage) {
        return new Usage(
                usage.path("promptTokenCount").asLong()
                        + usage.path("toolUsePromptTokenCount").asLong(),
                usage.path("candidatesTokenCount").asLong()
                        + usage.path("thoughtsTokenCount").asLong(),
                usage.path("cachedContentTokenCount").asLong(), 0);
    }
}
