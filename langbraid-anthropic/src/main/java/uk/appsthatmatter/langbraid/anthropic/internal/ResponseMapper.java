// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.ContentBlock;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.StopReason;

/** Converts the SDK's response to a LangBraid response. */
final class ResponseMapper {

    private static final ObjectMapper JSON = ObjectMappers.jsonMapper();
    private static final String FALLBACK = "fallback";
    /** Content that a declined attempt produced before a fallback, and that is never resent. */
    private static final Set<String> DROPPED_BEFORE_FALLBACK =
            Set.of("thinking", "redacted_thinking", "tool_use", "server_tool_use");

    private ResponseMapper() {}

    static ChatResponse response(Streamed streamed) {
        com.anthropic.models.messages.Message message = streamed.message();
        List<ContentBlock> blocks = message.content();
        int lastFallback = lastFallback(blocks);
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            if (i < lastFallback && DROPPED_BEFORE_FALLBACK.contains(type(block))) {
                continue;
            }
            parts.add(part(block));
        }
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, parts),
                stopReason(message),
                Usages.of(message.usage(), streamed.iterations()),
                message.model().toString());
    }

    private static Part part(ContentBlock block) {
        if (!block.isValid() || !isKnown(block)) {
            return new Part.Opaque(data(block._json().map(ResponseMapper::write).orElseThrow()));
        }
        ProviderData data = data(write(block.toParam()));
        if (block.isText()) {
            return new Part.Text(block.asText().text(), data);
        }
        if (block.isThinking()) {
            return new Part.Reasoning(block.asThinking().thinking(), data);
        }
        if (block.isToolUse()) {
            var use = block.asToolUse();
            return new Part.ToolCall(use.id(), use.name(), write(use._input()), data);
        }
        return new Part.Opaque(data);
    }

    private static boolean isKnown(ContentBlock block) {
        return block._json().isEmpty();
    }

    private static int lastFallback(List<ContentBlock> blocks) {
        int last = -1;
        for (int i = 0; i < blocks.size(); i++) {
            if (type(blocks.get(i)).equals(FALLBACK)) {
                last = i;
            }
        }
        return last;
    }

    private static String type(ContentBlock block) {
        JsonNode json = JSON.valueToTree(block._json().isPresent() ? block._json().get() : block);
        return json.path("type").asText();
    }

    private static StopReason stopReason(com.anthropic.models.messages.Message message) {
        String reason = message.stopReason().map(Object::toString).orElse("");
        return switch (reason) {
            case "end_turn", "stop_sequence" -> StopReason.COMPLETE;
            case "tool_use" -> StopReason.TOOL_CALLS;
            case "max_tokens" -> StopReason.MAX_TOKENS;
            case "refusal" -> StopReason.REFUSED;
            default -> StopReason.OTHER;
        };
    }

    private static ProviderData data(String json) {
        return new ProviderData(RequestSettings.PROVIDER, json);
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write " + value.getClass(), e);
        }
    }
}
