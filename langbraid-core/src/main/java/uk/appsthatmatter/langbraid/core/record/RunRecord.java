// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/** The public export of one run, in the format of {@code spec/run-record.schema.json}. */
public final class RunRecord {

    static final String FORMAT = "langbraid.run-record";
    static final String VERSION = "0.1-draft";

    private final JsonNode json;

    RunRecord(JsonNode json) {
        this.json = json;
    }

    /**
     * Reads an exported record.
     *
     * @throws IllegalArgumentException if it is not a run record in a supported version
     */
    public static RunRecord fromJson(String json) {
        JsonNode node;
        try {
            node = Json.parse(json);
        } catch (InvalidJsonException e) {
            throw new IllegalArgumentException("Not a run record: " + e.getMessage(), e);
        }
        if (!node.path("format").asText().equals(FORMAT)
                || !node.path("version").asText().equals(VERSION)) {
            throw new IllegalArgumentException("Not a run record in version " + VERSION);
        }
        return new RunRecord(node);
    }

    public String toJson() {
        return Json.write(json);
    }

    JsonNode json() {
        return json;
    }
}
