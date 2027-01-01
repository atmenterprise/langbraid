// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Lets the model read more of a tool result that was saved because it is large. */
public record ReadResultTool(ToolSpec spec) implements Tool {

    static final String ID = "id";
    static final String OFFSET = "offset";
    static final String LENGTH = "length";

    public static ReadResultTool of(Prompts prompts) {
        return new ReadResultTool(new ToolSpec(ContextPolicy.READ_RESULT,
                prompts.readResultDescription(), Json.write(inputSchema()),
                ToolEffect.READ_ONLY));
    }

    private static ObjectNode inputSchema() {
        ObjectNode schema = Json.object().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject(ID).put("type", "string");
        properties.putObject(OFFSET).put("type", "integer");
        properties.putObject(LENGTH).put("type", "integer");
        schema.putArray("required").add(ID);
        return schema.put("additionalProperties", false);
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("Saved results can only be read by an agent");
        }
        return caller.run().results().read(caller.callId(), argumentsJson);
    }
}
