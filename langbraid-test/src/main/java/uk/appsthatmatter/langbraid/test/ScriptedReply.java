// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** One prepared reply of a {@link ScriptedModel}. */
@FunctionalInterface
public interface ScriptedReply {

    /** What each reply reports unless {@link #withUsage} changes it. */
    Usage DEFAULT_USAGE = new Usage(10, 5);

    ChatResponse respond(ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException;

    /** Streams each chunk, and then completes with all of them as one text. */
    static ScriptedReply text(String... chunks) {
        return (request, onDelta) -> {
            for (String chunk : chunks) {
                onDelta.accept(new ChatDelta.Text(chunk));
            }
            return response(StopReason.COMPLETE, new Part.Text(String.join("", chunks)));
        };
    }

    static ScriptedReply toolCalls(Part.ToolCall... calls) {
        return message(StopReason.TOOL_CALLS, calls);
    }

    static Part.ToolCall toolCall(String id, String name, String argumentsJson) {
        return new Part.ToolCall(id, name, argumentsJson, null);
    }

    /** Replies with exactly these parts and streams nothing. */
    static ScriptedReply message(StopReason stopReason, Part... parts) {
        return (request, onDelta) -> response(stopReason, parts);
    }

    /** Streams the chunks, and then fails. */
    static ScriptedReply failure(boolean retryable, String... chunks) {
        return (request, onDelta) -> {
            for (String chunk : chunks) {
                onDelta.accept(new ChatDelta.Text(chunk));
            }
            throw new ModelException("scripted failure", retryable, null);
        };
    }

    /** Never answers, and fails when the run is stopped. */
    static ScriptedReply hang() {
        return (request, onDelta) -> {
            try {
                new CountDownLatch(1).await();
                throw new IllegalStateException("unreachable");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelException("interrupted", false, e);
            }
        };
    }

    /** The same reply with different usage. */
    default ScriptedReply withUsage(Usage usage) {
        return (request, onDelta) -> {
            ChatResponse reply = respond(request, onDelta);
            return new ChatResponse(reply.message(), reply.stopReason(), usage, reply.model());
        };
    }

    private static ChatResponse response(StopReason stopReason, Part... parts) {
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, List.of(parts)),
                stopReason,
                DEFAULT_USAGE,
                ScriptedModel.MODEL_NAME);
    }
}
