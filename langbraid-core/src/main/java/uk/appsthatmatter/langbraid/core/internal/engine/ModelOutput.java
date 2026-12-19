// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;

/** Streams the output of one model call, or holds it back until it has been accepted. */
final class ModelOutput implements Consumer<ChatDelta> {

    private final RunEvents events;
    private final String callId;
    private final boolean hold;
    private Runnable onFirstOutput = () -> { };
    private boolean received;
    private boolean published;

    ModelOutput(RunEvents events, String callId, boolean hold) {
        this.events = events;
        this.callId = callId;
        this.hold = hold;
    }

    /** Runs once, when the model's first output arrives, even if it is held back. */
    void onFirstOutput(Runnable value) {
        onFirstOutput = value;
    }

    @Override
    public void accept(ChatDelta delta) {
        if (!received) {
            received = true;
            onFirstOutput.run();
        }
        if (!hold) {
            published = true;
            events.delta(callId, delta);
        }
    }

    /**
     * Confirms what was streamed. Held output is taken from the accepted message and not from
     * the model's deltas, because an interceptor may have removed something.
     */
    void complete(Message accepted, int messageIndex) {
        if (hold) {
            accepted.parts().forEach(this::publishHeld);
        }
        events.messageCompleted(callId, messageIndex);
    }

    /** Withdraws anything already streamed. */
    void discard() {
        if (published) {
            published = false;
            events.attemptDiscarded(callId);
        }
    }

    private void publishHeld(Part part) {
        switch (part) {
            case Part.Text text -> events.delta(callId, new ChatDelta.Text(text.text()));
            case Part.Reasoning reasoning ->
                    events.delta(callId, new ChatDelta.Reasoning(reasoning.text()));
            default -> {
                // Tool calls have their own events.
            }
        }
    }
}
