// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.message.Message;

/**
 * One model response and what is known about its tool calls, or the point just before the next
 * model call.
 *
 * @param message the response, or null if the model must be called next
 * @param stream the response's streamed output, or null if it was streamed in an earlier
 *     segment
 * @param states the tool calls already requested, by the model's ID for each call
 * @param causes what leads to the next model call, if there is no response yet
 */
record Turn(
        String callId,
        Message message,
        int position,
        ModelOutput stream,
        Map<String, ToolCallState> states,
        List<String> causes) {

    Turn(String callId, Message message, int position, ModelOutput stream,
            Map<String, ToolCallState> states) {
        this(callId, message, position, stream, states, List.of());
    }

    static Turn callModel(List<String> causes) {
        return new Turn(null, null, -1, null, Map.of(), causes);
    }

    void complete() {
        if (stream != null) {
            stream.complete(message, position);
        }
    }

    void discard() {
        if (stream != null) {
            stream.discard();
        }
    }
}
