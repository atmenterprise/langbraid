// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** A tool that an MCP server runs. */
final class McpTool implements Tool {

    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() { };

    private final String server;
    private final McpConnection connection;
    private final ToolSpec spec;

    McpTool(String server, McpConnection connection, ToolSpec spec) {
        this.server = server;
        this.connection = connection;
        this.spec = spec;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    /** A result the server marks as an error is reported to the model as one. */
    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) throws Exception {
        Map<String, Object> arguments = McpServers.json().readValue(argumentsJson, ARGUMENTS);
        McpConnection.CallResult result = connection.call(spec.name(), arguments);
        return result.error() ? ToolOutput.error(result.text()) : ToolOutput.of(result.text());
    }

    @Override
    public String toString() {
        return server + "/" + spec.name();
    }
}
