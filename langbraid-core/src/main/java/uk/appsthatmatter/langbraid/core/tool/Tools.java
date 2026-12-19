// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonType;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonTypes;

/** Creates tools from functions. */
public final class Tools {

    private Tools() {}

    /**
     * Creates a tool whose input schema comes from a record.
     *
     * @throws IllegalArgumentException if the record contains an unsupported type
     */
    public static <I extends Record> Tool of(
            String name,
            String description,
            Class<I> inputType,
            ToolEffect effect,
            ToolFunction<I> function) {
        JsonType input = JsonTypes.of(inputType);
        String schema = Json.write(input.schema());
        return new FunctionTool<>(
                new ToolSpec(name, description, schema, effect), inputType, input, function);
    }

    private record FunctionTool<I extends Record>(
            ToolSpec spec, Class<I> inputType, JsonType input, ToolFunction<I> function)
            implements Tool {

        @Override
        public ToolOutput call(String argumentsJson, ToolContext context) throws Exception {
            I arguments = inputType.cast(input.read(Json.parse(argumentsJson), ""));
            Object result = function.apply(arguments, context);
            return switch (result) {
                case ToolOutput output -> output;
                case String text -> ToolOutput.of(text);
                case null -> ToolOutput.of("");
                default -> ToolOutput.of(Json.write(result));
            };
        }
    }
}
