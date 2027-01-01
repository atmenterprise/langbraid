// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/** Writes values together with whether they were recorded, redacted or never known. */
final class ValueCapture {

    private final Redaction redaction;

    ValueCapture(Redaction redaction) {
        this.redaction = redaction;
    }

    ObjectNode text(Redaction.Field field, String toolName, String value) {
        return capture(field, toolName, Json.toNode(value));
    }

    /** Captures a tool's result, unless the results of one of these tools are redacted. */
    ObjectNode toolResult(Set<String> tools, String value) {
        return redactedTool(tools)
                .map(tool -> text(Redaction.Field.TOOL_RESULT, tool, value))
                .orElseGet(() -> Json.object().put("state", "recorded").put("value", value));
    }

    /** Captures a tool's arguments, which for {@code read_result} say what was read. */
    ObjectNode arguments(String tool, Set<String> tools, String value) {
        return tool.equals(ContextPolicy.READ_RESULT) && isResultRedacted(tools)
                ? toolResult(tools, value)
                : json(Redaction.Field.TOOL_ARGUMENTS, tool, value);
    }

    /** Whether the results of one of these tools are redacted. */
    boolean isResultRedacted(Set<String> tools) {
        return redactedTool(tools).isPresent();
    }

    /**
     * Captures text that a model was given or wrote to summarise a conversation. It can repeat
     * what these tools were asked and returned, so it is redacted if any of that is.
     */
    ObjectNode derived(Set<String> tools, String value) {
        for (String tool : new TreeSet<>(tools)) {
            for (Redaction.Field field : List.of(
                    Redaction.Field.TOOL_RESULT, Redaction.Field.TOOL_ARGUMENTS)) {
                if (isRedacted(field, tool)) {
                    return text(field, tool, value);
                }
            }
        }
        return text(Redaction.Field.MESSAGE_TEXT, null, value);
    }

    private Optional<String> redactedTool(Set<String> tools) {
        return tools.stream()
                .filter(tool -> isRedacted(Redaction.Field.TOOL_RESULT, tool))
                .findFirst();
    }

    /** Captures text that should be JSON, but keeps it as text if it isn't. */
    ObjectNode json(Redaction.Field field, String toolName, String value) {
        try {
            return capture(field, toolName, Json.parse(value));
        } catch (InvalidJsonException e) {
            return text(field, toolName, value);
        }
    }

    boolean isRedacted(Redaction.Field field, String toolName) {
        return redaction.reasonToRedact(field, toolName).isPresent();
    }

    static ObjectNode notRecorded(String reason) {
        return Json.object().put("state", "not_recorded").put("reason", reason);
    }

    private ObjectNode capture(Redaction.Field field, String toolName, JsonNode value) {
        return redaction.reasonToRedact(field, toolName)
                .map(reason -> Json.object().put("state", "redacted").put("reason", reason))
                .orElseGet(() -> {
                    ObjectNode captured = Json.object().put("state", "recorded");
                    captured.set("value", value);
                    return captured;
                });
    }
}
