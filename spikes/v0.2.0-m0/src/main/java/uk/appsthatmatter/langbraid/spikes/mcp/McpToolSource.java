// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Starts an MCP server as a child process and offers its allow-listed tools to agents. A sketch
 * of what langbraid-mcp could do, not its design.
 *
 * <p>Rules from PLAN.md section 8: only allow-listed tools are offered, every tool is SIDE_EFFECT
 * unless the application rates it, and the server's own hints change nothing.
 */
final class McpToolSource implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private final String name;
    private final McpSyncClient client;
    private final McpSchema.InitializeResult initialized;
    private final Duration startup;

    private McpToolSource(String name, McpSyncClient client, McpSchema.InitializeResult init,
            Duration startup) {
        this.name = name;
        this.client = client;
        this.initialized = init;
        this.startup = startup;
    }

    static McpToolSource start(String name, List<String> command) {
        long started = System.nanoTime();
        ServerParameters parameters = ServerParameters.builder(command.getFirst())
                .args(command.subList(1, command.size()))
                .build();
        StdioClientTransport transport =
                new StdioClientTransport(parameters, new JacksonMcpJsonMapper(JSON));
        // Servers write logs to stderr. They say nothing about the protocol.
        transport.setStdErrorHandler(line -> { });
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(60))
                .clientInfo(new McpSchema.Implementation("langbraid-spike", "0.0.0"))
                .build();
        McpSchema.InitializeResult init = client.initialize();
        return new McpToolSource(name, client, init,
                Duration.ofNanos(System.nanoTime() - started));
    }

    String protocolVersion() {
        return initialized.protocolVersion();
    }

    Duration startup() {
        return startup;
    }

    /** Every tool the server lists, with its own hints. */
    List<McpSchema.Tool> listed() {
        return client.listTools().tools();
    }

    /**
     * The allow-listed tools.
     *
     * @param allowed the tools to offer, each with the rating the application gives it, or null
     *     for the default, SIDE_EFFECT
     */
    List<Tool> tools(Map<String, ToolEffect> allowed) {
        List<Tool> tools = new ArrayList<>();
        for (McpSchema.Tool tool : listed()) {
            if (!allowed.containsKey(tool.name())) {
                continue;
            }
            ToolEffect effect = allowed.get(tool.name()) == null
                    ? ToolEffect.SIDE_EFFECT
                    : allowed.get(tool.name());
            tools.add(new McpTool(new ToolSpec(tool.name(), tool.description(),
                    write(tool.inputSchema()), effect)));
        }
        return tools;
    }

    @Override
    public void close() {
        client.closeGracefully();
    }

    @Override
    public String toString() {
        return name;
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private final class McpTool implements Tool {

        private final ToolSpec spec;

        McpTool(ToolSpec spec) {
            this.spec = spec;
        }

        @Override
        public ToolSpec spec() {
            return spec;
        }

        @Override
        public ToolOutput call(String argumentsJson, ToolContext context) throws Exception {
            McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(
                    spec.name(), JSON.readValue(argumentsJson, MAP)));
            String text = result.content().stream()
                    .map(content -> content instanceof McpSchema.TextContent t
                            ? t.text()
                            : "[" + content.type() + " content]")
                    .collect(Collectors.joining("\n"));
            return Boolean.TRUE.equals(result.isError())
                    ? ToolOutput.error(text)
                    : ToolOutput.of(text);
        }
    }
}
