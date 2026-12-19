// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
