// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.mcp.internal.McpTool;
import uk.appsthatmatter.langbraid.mcp.internal.ModernConnection;
import uk.appsthatmatter.langbraid.mcp.internal.StandardConnection;

/**
 * The MCP servers an application uses, and which of their tools agents may call. The tools can
 * be written in any language.
 *
 * <pre>{@code
 * try (McpServers mcp = McpServers.builder()
 *         .stdio("files", "uvx", "my-file-server")
 *         .http("tickets", URI.create("https://tickets.example.com/mcp"))
 *         .allow("tickets", "search_tickets", "get_ticket")
 *         .rate("tickets", "search_tickets", ToolEffect.READ_ONLY)
 *         .build()) {
 *     Agent<String> agent = Agent.builder("support")
 *             .model(model)
 *             .tools(mcp.tools("tickets"))
 *             .build();
 * }
 * }</pre>
 *
 * <p>Only the tools the application allows are offered. Each is a {@link ToolEffect#SIDE_EFFECT}
 * unless the application rates it lower: what a server says about its own tools changes
 * nothing. A tool's description and input schema come from its server, and are part of the
 * agent's definition. If either changes, a paused run that uses the tool resumes only if the
 * application allows a changed agent.
 *
 * <p>Each server is connected when its tools are first asked for. The client speaks MCP
 * 2026-07-28 if the server does, and otherwise the revision the server supports.
 */
public final class McpServers implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, McpConnection.Address> addresses;
    private final Map<String, Map<String, ToolEffect>> allowed;
    private final Function<McpConnection.Address, McpConnection> connector;
    private final Supplier<? extends Map<String, ?>> callMeta;
    private final Map<String, McpConnection> connections = new LinkedHashMap<>();
    private boolean closed;

    private McpServers(Builder builder) {
        this.addresses = Map.copyOf(builder.addresses);
        Map<String, Map<String, ToolEffect>> copy = new LinkedHashMap<>();
        builder.allowed.forEach((server, tools) ->
                copy.put(server, java.util.Collections.unmodifiableMap(
                        new LinkedHashMap<>(tools))));
        this.allowed = Map.copyOf(copy);
        this.callMeta = builder.callMeta;
        this.connector = builder.connector != null
                ? builder.connector
                : address -> connect(address, builder.timeout);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * The tools of a server that the application allows, in the order they were allowed, as
     * the server describes them now.
     *
     * @throws IllegalArgumentException if there is no such server, or it has no allowed tools
     * @throws IllegalStateException if the server can't be reached, or lacks an allowed tool
     */
    public List<Tool> tools(String server) {
        Map<String, ToolEffect> tools = allowed.get(server);
        if (!addresses.containsKey(server)) {
            throw new IllegalArgumentException("There is no MCP server named " + server);
        }
        if (tools == null || tools.isEmpty()) {
            throw new IllegalArgumentException("No tools of MCP server " + server
                    + " are allowed. Allow them by name with allow(server, tools...).");
        }
        McpConnection connection = connection(server);
        Map<String, McpConnection.ListedTool> listed = new LinkedHashMap<>();
        connection.listTools().forEach(tool -> listed.put(tool.name(), tool));
        List<Tool> result = new ArrayList<>();
        tools.forEach((name, effect) -> {
            McpConnection.ListedTool tool = listed.get(name);
            if (tool == null) {
                throw new IllegalStateException(
                        "MCP server " + server + " has no tool named " + name);
            }
            result.add(new McpTool(server, connection, new ToolSpec(tool.name(),
                    tool.description(), write(tool.inputSchema()), effect), callMeta));
        });
        return List.copyOf(result);
    }

    /**
     * Supplies a server's allowed tools when each run starts, so that a long-lived agent sees
     * the server's current descriptions.
     */
    public ToolProvider toolProvider(String server) {
        Objects.requireNonNull(server, "server");
        return context -> tools(server);
    }

    /** The MCP revision agreed with a server, connecting to it if necessary. */
    public String protocolVersion(String server) {
        if (!addresses.containsKey(server)) {
            throw new IllegalArgumentException("There is no MCP server named " + server);
        }
        return connection(server).protocolVersion();
    }

    /** Disconnects from every server, and stops those started as processes. */
    @Override
    public synchronized void close() {
        closed = true;
        connections.values().forEach(McpConnection::close);
        connections.clear();
    }

    private synchronized McpConnection connection(String server) {
        if (closed) {
            throw new IllegalStateException("The MCP servers are closed");
        }
        return connections.computeIfAbsent(server, name -> {
            try {
                return Objects.requireNonNull(connector.apply(addresses.get(name)));
            } catch (RuntimeException e) {
                throw new IllegalStateException(
                        "Can't connect to MCP server " + name + ": " + e.getMessage(), e);
            }
        });
    }

    private static McpConnection connect(McpConnection.Address address, Duration timeout) {
        McpJsonMapper json = new JacksonMcpJsonMapper(new ObjectMapper());
        String version = McpServers.class.getPackage().getImplementationVersion();
        String clientVersion = version == null ? "dev" : version;
        McpConnection modern = ModernConnection.connect(address, json, timeout, clientVersion);
        return modern != null
                ? modern
                : StandardConnection.connect(address, json, timeout, clientVersion);
    }

    static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Can't write a tool's input schema", e);
        }
    }

    public static final class Builder {

        private final Map<String, McpConnection.Address> addresses = new LinkedHashMap<>();
        private final Map<String, Map<String, ToolEffect>> allowed = new LinkedHashMap<>();
        private Duration timeout = Duration.ofSeconds(60);
        private Supplier<? extends Map<String, ?>> callMeta = Map::of;
        private Function<McpConnection.Address, McpConnection> connector;

        private Builder() {}

        /** A server started as a child process, such as {@code stdio("files", "uvx", "x")}. */
        public Builder stdio(String name, String command, String... args) {
            List<String> line = new ArrayList<>();
            line.add(Objects.requireNonNull(command, "command"));
            line.addAll(List.of(args));
            return stdio(name, line, Map.of());
        }

        /**
         * A server started as a child process.
         *
         * @param environment variables added to the process's environment
         */
        public Builder stdio(String name, List<String> command, Map<String, String> environment) {
            return add(name, new McpConnection.Address.Stdio(command, environment));
        }

        /** A server reached over streamable HTTP, such as {@code https://host/mcp}. */
        public Builder http(String name, URI uri) {
            return add(name, new McpConnection.Address.Http(uri));
        }

        /** Lets agents call these tools of a server. Each is a side effect unless rated. */
        public Builder allow(String server, String... tools) {
            for (String tool : tools) {
                allowed(server).putIfAbsent(Objects.requireNonNull(tool, "tool"),
                        ToolEffect.SIDE_EFFECT);
            }
            return this;
        }

        /**
         * Allows a tool and gives it the application's rating, for example
         * {@link ToolEffect#READ_ONLY} for a tool known only to read. The rating decides
         * whether the tool runs again when a run resumes after a crash.
         */
        public Builder rate(String server, String tool, ToolEffect effect) {
            allowed(server).put(Objects.requireNonNull(tool, "tool"),
                    Objects.requireNonNull(effect, "effect"));
            return this;
        }

        /** How long a request to a server may take. 60 seconds unless set. */
        public Builder timeout(Duration value) {
            Objects.requireNonNull(value, "timeout");
            if (!value.isPositive()) {
                throw new IllegalArgumentException("The timeout must be positive");
            }
            timeout = value;
            return this;
        }

        /**
         * Adds fields to the {@code _meta} of every tool call, asked for on the thread that
         * calls the tool. To pass the agent's trace to tools, with {@code langbraid-otel}:
         *
         * <pre>{@code
         * .callMeta(() -> TraceContext.inject(openTelemetry))
         * }</pre>
         *
         * <p>A tool that reads {@code traceparent} from {@code _meta} can then put its own spans
         * in the agent's trace, as the MCP specification describes.
         */
        public Builder callMeta(Supplier<? extends Map<String, ?>> value) {
            callMeta = Objects.requireNonNull(value, "callMeta");
            return this;
        }

        /** Replaces how servers are reached, for tests. */
        Builder connector(Function<McpConnection.Address, McpConnection> value) {
            connector = value;
            return this;
        }

        /** @throws IllegalArgumentException if a tool is allowed for an unknown server */
        public McpServers build() {
            for (String server : allowed.keySet()) {
                if (!addresses.containsKey(server)) {
                    throw new IllegalArgumentException("Tools are allowed for MCP server "
                            + server + ", which isn't added");
                }
            }
            return new McpServers(this);
        }

        private Builder add(String name, McpConnection.Address address) {
            Objects.requireNonNull(name, "name");
            if (addresses.putIfAbsent(name, address) != null) {
                throw new IllegalArgumentException("There is already an MCP server named " + name);
            }
            return this;
        }

        private Map<String, ToolEffect> allowed(String server) {
            return allowed.computeIfAbsent(Objects.requireNonNull(server, "server"),
                    name -> new LinkedHashMap<>());
        }
    }
}
