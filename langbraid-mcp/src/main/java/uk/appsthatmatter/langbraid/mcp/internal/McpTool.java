// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** A tool that an MCP server runs. Each call uses the connection of the run that makes it. */
public final class McpTool implements Tool {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() { };

    /** Lets a server recognise a call that is sent again. MCP has no field of its own for it. */
    private static final String IDEMPOTENCY_KEY = "uk.appsthatmatter.langbraid/idempotency-key";

    private final String server;
    private final String name;
    private final ConnectionPool connections;
    private final ToolSpec spec;
    private final Supplier<? extends Map<String, ?>> meta;

    /**
     * @param name the server's name for the tool
     * @param spec what the model is told, where the name may have a prefix
     */
    public McpTool(String server, String name, ConnectionPool connections, ToolSpec spec,
            Supplier<? extends Map<String, ?>> meta) {
        this.server = server;
        this.name = name;
        this.connections = connections;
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
        Map<String, Object> fields = meta(context);
        McpConnection.CallResult result = connections.use(server, context,
                spec.effect() != ToolEffect.SIDE_EFFECT, "the call to " + spec.name(),
                connection -> connection.call(name, arguments, fields));
        return result.error() ? ToolOutput.error(result.text()) : ToolOutput.of(result.text());
    }

    /** Asked on the calling thread, where the tool call's span is current. */
    private Map<String, Object> meta(ToolContext context) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (spec.effect() == ToolEffect.IDEMPOTENT && context != null) {
            fields.put(IDEMPOTENCY_KEY, context.idempotencyKey());
        }
        Map<String, ?> given = meta.get();
        if (given != null) {
            fields.putAll(given);
        }
        return Map.copyOf(fields);
    }

    @Override
    public String toString() {
        return server + "/" + name;
    }
}
