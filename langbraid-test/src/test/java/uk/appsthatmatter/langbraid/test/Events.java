// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.event.RunEventJson;

/** Collects events and shows them in a short form that is easy to compare. */
final class Events implements Consumer<RunEvent> {

    private final List<RunEvent> received = new CopyOnWriteArrayList<>();

    @Override
    public void accept(RunEvent event) {
        Spec.check("run-event", RunEventJson.write(event));
        received.add(event);
    }

    List<RunEvent> all() {
        return received;
    }

    List<String> summary() {
        return received.stream().map(Events::describe).toList();
    }

    private static String describe(RunEvent event) {
        return switch (event) {
            case RunEvent.RunStarted e -> (e.resumed() ? "resumed " : "started ") + e.agentName();
            case RunEvent.TextDelta e -> "text " + e.text();
            case RunEvent.ReasoningDelta e -> "reasoning " + e.text();
            case RunEvent.AttemptDiscarded e -> "discarded";
            case RunEvent.MessageCompleted e -> "message " + e.messageIndex();
            case RunEvent.ToolStarted e -> "tool " + e.toolName();
            case RunEvent.ToolFinished e ->
                    "tool " + e.toolName() + switch (e.status()) {
                        case SUCCEEDED -> " done";
                        case FAILED -> " failed";
                        case REJECTED -> " rejected";
                    };
            case RunEvent.DecisionRequested e -> "decide " + e.pending().toolName();
            case RunEvent.RunFinished e -> "finished " + e.status();
            case RunEvent.StepStarted e -> "step " + e.node();
            case RunEvent.StepFinished e -> "step " + e.node() + " -> " + e.next();
            default -> "unknown";
        };
    }
}
