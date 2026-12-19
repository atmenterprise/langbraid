// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.event;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/** Writes events in the language-neutral format of {@code spec/run-event.schema.json}. */
public final class RunEventJson {

    private static final String VERSION = "0.1-draft";

    private RunEventJson() {}

    /** Returns the event as JSON. Events with no standard form are written as type "custom". */
    public static String write(RunEvent event) {
        RunEvent.Header header = event.header();
        ObjectNode json = Json.object()
                .put("version", VERSION)
                .put("runId", header.runId().value())
                .put("sequence", header.sequence())
                .put("at", header.at().toString());
        if (header.callId() != null) {
            json.put("operationId", header.callId());
        }
        if (header.parentCallId() != null) {
            json.put("parentId", header.parentCallId());
        }
        switch (event) {
            case RunEvent.RunStarted e -> json.put("type", "run_started")
                    .put("agent", e.agentName())
                    .put("resumed", e.resumed());
            case RunEvent.TextDelta e -> json.put("type", "text_delta").put("text", e.text());
            case RunEvent.ReasoningDelta e ->
                    json.put("type", "reasoning_delta").put("text", e.text());
            case RunEvent.AttemptDiscarded e -> json.put("type", "attempt_discarded");
            case RunEvent.MessageCompleted e ->
                    json.put("type", "message_completed").put("messageIndex", e.messageIndex());
            case RunEvent.ToolStarted e ->
                    json.put("type", "tool_started").put("tool", e.toolName());
            case RunEvent.ToolFinished e -> json.put("type", "tool_finished")
                    .put("tool", e.toolName())
                    .put("status", lowerCase(e.status()));
            case RunEvent.DecisionRequested e -> json.put("type", "decision_requested")
                    .put("tool", e.pending().toolName())
                    .put("reason", lowerCase(e.pending().reason()));
            case RunEvent.RunFinished e ->
                    json.put("type", "run_finished").put("status", lowerCase(e.status()));
            case RunEvent.StepStarted e -> json.put("type", "step_started").put("node", e.node());
            case RunEvent.StepFinished e -> json.put("type", "step_finished")
                    .put("node", e.node())
                    .put("next", e.next());
            default -> json.put("type", "custom");
        }
        return Json.write(json);
    }

    private static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
