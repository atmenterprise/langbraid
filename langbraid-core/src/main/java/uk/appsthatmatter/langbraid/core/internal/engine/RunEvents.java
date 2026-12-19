// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Publishes the events of one run. */
final class RunEvents {

    private final EventSink sink;
    private final RunId run;
    private final String parentCallId;
    // These are only used while the sink delivers, which it does one event at a time.
    private long next;
    private boolean finished;

    /** @param parentCallId the tool call that started this run, or null */
    RunEvents(EventSink sink, RunId run, String parentCallId) {
        this.sink = sink;
        this.run = run;
        this.parentCallId = parentCallId;
    }

    EventSink sink() {
        return sink;
    }

    void runStarted(String agentName, boolean resumed) {
        publish(null, parentCallId,
                header -> new RunEvent.RunStarted(header, agentName, resumed));
    }

    void delta(String callId, ChatDelta delta) {
        switch (delta) {
            case ChatDelta.Text text -> publish(callId, parentCallId,
                    header -> new RunEvent.TextDelta(header, text.text()));
            case ChatDelta.Reasoning reasoning -> publish(callId, parentCallId,
                    header -> new RunEvent.ReasoningDelta(header, reasoning.text()));
            default -> {
                // A kind that this version doesn't know. The complete message still has it.
            }
        }
    }

    void attemptDiscarded(String callId) {
        publish(callId, parentCallId, RunEvent.AttemptDiscarded::new);
    }

    void messageCompleted(String callId, int messageIndex) {
        publish(callId, parentCallId,
                header -> new RunEvent.MessageCompleted(header, messageIndex));
    }

    void toolStarted(String callId, String modelCallId, String toolName) {
        publish(callId, modelCallId, header -> new RunEvent.ToolStarted(header, toolName));
    }

    void toolFinished(
            String callId, String modelCallId, String toolName, RunEvent.ToolStatus status) {
        publish(callId, modelCallId,
                header -> new RunEvent.ToolFinished(header, toolName, status));
    }

    void decisionRequested(String modelCallId, PendingDecision pending) {
        publish(pending.callId(), modelCallId,
                header -> new RunEvent.DecisionRequested(header, pending));
    }

    void stepStarted(String callId, String node) {
        publish(callId, parentCallId, header -> new RunEvent.StepStarted(header, node));
    }

    void stepFinished(String callId, String node, String next) {
        publish(callId, parentCallId, header -> new RunEvent.StepFinished(header, node, next));
    }

    void runFinished(RunStatus status) {
        publish(null, parentCallId, header -> new RunEvent.RunFinished(header, status));
    }

    private void publish(
            String callId, String parent, Function<RunEvent.Header, RunEvent> event) {
        sink.deliver(() -> {
            if (finished) {
                // A tool that outlived its run has nothing left to report to.
                return Optional.empty();
            }
            RunEvent created = event.apply(
                    new RunEvent.Header(run, next++, Instant.now(), callId, parent));
            finished = created instanceof RunEvent.RunFinished;
            return Optional.of(created);
        });
    }
}
