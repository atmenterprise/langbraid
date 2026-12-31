// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Reads a server's resource or prompt for the model. */
public final class McpTextTool implements Tool {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() { };

    /** Gets the text for the model's arguments. */
    @FunctionalInterface
    public interface Reader {
        String read(Map<String, String> arguments, RunContext run);
    }

    private final ToolSpec spec;
    private final Reader reader;

    public McpTextTool(ToolSpec spec, Reader reader) {
        this.spec = spec;
        this.reader = reader;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) throws Exception {
        Map<String, String> arguments = new LinkedHashMap<>();
        JSON.readValue(argumentsJson, ARGUMENTS).forEach((name, value) -> {
            if (value != null) {
                arguments.put(name, value.toString());
            }
        });
        return ToolOutput.of(reader.read(arguments, context));
    }

    @Override
    public String toString() {
        return spec.name();
    }
}
