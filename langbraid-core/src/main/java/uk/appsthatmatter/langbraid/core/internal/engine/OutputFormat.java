// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonType;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonTypes;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** How an agent asks for its answer, and how the answer becomes a Java value. */
public final class OutputFormat<T> {

    private enum Mode {
        /** Any text is an answer. */
        TEXT,
        /** The provider makes the model follow a schema. */
        NATIVE,
        /** The model submits the answer by calling a tool. */
        TOOL
    }

    private final Mode mode;
    private final Class<T> type;
    private final JsonType jsonType;

    private OutputFormat(Mode mode, Class<T> type, JsonType jsonType) {
        this.mode = mode;
        this.type = type;
        this.jsonType = jsonType;
    }

    public static OutputFormat<String> text() {
        return new OutputFormat<>(Mode.TEXT, String.class, null);
    }

    /**
     * Uses the model's structured output if it has it, or a tool if not.
     *
     * @throws IllegalArgumentException if the record contains an unsupported type
     */
    public static <T> OutputFormat<T> of(Class<T> type, ModelInfo model) {
        Mode mode = model.supports(ModelInfo.Capability.STRUCTURED_OUTPUT)
                ? Mode.NATIVE : Mode.TOOL;
        return new OutputFormat<>(mode, type, JsonTypes.of(type.asSubclass(Record.class)));
    }

    public boolean needsTool() {
        return mode == Mode.TOOL;
    }

    /** The schema to send with each request, or null. */
    String requestSchemaJson() {
        return mode == Mode.NATIVE ? Json.write(jsonType.schema()) : null;
    }

    /** The tool that collects the answer, if this format needs one. */
    Optional<ToolSpec> tool(Prompts prompts) {
        if (mode != Mode.TOOL) {
            return Optional.empty();
        }
        return Optional.of(new ToolSpec(
                prompts.outputToolName(),
                prompts.outputToolDescription(),
                Json.write(jsonType.schema()),
                ToolEffect.READ_ONLY));
    }

    /** Reads an answer as the journal stores it. */
    T readStored(String outputJson) {
        JsonNode stored = Json.parse(outputJson);
        return type.cast(mode == Mode.TEXT ? stored.asText() : jsonType.read(stored, ""));
    }

    /** @throws InvalidJsonException if the answer does not match the format */
    T read(String answer) {
        return type.cast(mode == Mode.TEXT ? answer : jsonType.read(Json.parse(answer), ""));
    }
}
