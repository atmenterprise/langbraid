// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** A tool that an MCP server runs. */
public final class McpTool implements Tool {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() { };

    private final String server;
    private final McpConnection connection;
    private final ToolSpec spec;
    private final Supplier<? extends Map<String, ?>> meta;

    public McpTool(String server, McpConnection connection, ToolSpec spec,
            Supplier<? extends Map<String, ?>> meta) {
        this.server = server;
        this.connection = connection;
        this.spec = spec;
        this.meta = meta;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    /** A result the server marks as an error is reported to the model as one. */
    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) throws Exception {
        Map<String, Object> arguments = JSON.readValue(argumentsJson, ARGUMENTS);
        McpConnection.CallResult result = connection.call(spec.name(), arguments, meta());
        return result.error() ? ToolOutput.error(result.text()) : ToolOutput.of(result.text());
    }

    /** Asked on the calling thread, where the tool call's span is current. */
    private Map<String, Object> meta() {
        Map<String, ?> fields = meta.get();
        return fields == null ? Map.of() : Map.copyOf(fields);
    }

    @Override
    public String toString() {
        return server + "/" + spec.name();
    }
}
