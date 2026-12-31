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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.mcp.internal.Authorization;
import uk.appsthatmatter.langbraid.mcp.internal.AuthorizedConnection;
import uk.appsthatmatter.langbraid.mcp.internal.ConnectionPool;
import uk.appsthatmatter.langbraid.mcp.internal.Credential;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.mcp.internal.McpTextTool;
import uk.appsthatmatter.langbraid.mcp.internal.McpTool;
import uk.appsthatmatter.langbraid.mcp.internal.ModernConnection;
import uk.appsthatmatter.langbraid.mcp.internal.StandardConnection;
import uk.appsthatmatter.langbraid.mcp.internal.Texts;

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
 * 2026-07-28 if the server does, and otherwise the revision the server supports. A server
 * reached over HTTP has a separate connection for each tenant, and never uses one for another. A
 * server started as a process is shared by all tenants.
 *
 * <p>A lost connection is opened again. A call whose answer was lost is repeated only if the
 * tool is {@link ToolEffect#READ_ONLY} or {@link ToolEffect#IDEMPOTENT}.
 */
public final class McpServers implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(McpServers.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** What all supported model providers accept. */
    private static final Pattern TOOL_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

    /** The most characters of a description, and of an input schema, that a model is given. */
    private static final int LONGEST_DESCRIPTION = 10_000;
    private static final int LONGEST_SCHEMA = 200_000;
    private static final String READ_RESOURCE = "read_resource";
    private static final String PROMPT = "prompt_";

    private final Map<String, Allowed> allowed;
    private final Supplier<? extends Map<String, ?>> callMeta;
    private final int maxTextLength;
    private final ConnectionPool connections;

    private McpServers(Builder builder) {
        Map<String, Allowed> copy = new LinkedHashMap<>();
        builder.addresses.keySet().forEach(server ->
                copy.put(server, builder.allowed(server).copy()));
        this.allowed = Map.copyOf(copy);
        this.callMeta = builder.callMeta;
        this.maxTextLength = builder.maxTextLength;
        Duration timeout = builder.timeout;
        this.connections = new ConnectionPool(builder.endpoints(),
                builder.connector != null
                        ? builder.connector
                        : address -> connect(address, timeout),
                new ConnectionPool.Limits(builder.maxConnections, builder.idleTimeout,
                        builder.checkAfter, timeout));
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * The tools of a server that the application allows, in the order they were allowed, as
     * the server describes them now. If the application allows resources or prompts of the
     * server, tools that read them follow.
     *
     * <p>If the server has credentials per tenant, use {@link #toolProvider} or
     * {@link #tools(String, RunContext)}.
     *
     * @throws IllegalArgumentException if there is no such server, or nothing of it is allowed
     * @throws IllegalStateException if the server can't be reached, lacks an allowed tool or
     *         prompt, or needs a run to know its credentials
     */
    public List<Tool> tools(String server) {
        return tools(server, null);
    }

    /**
     * The tools of a server as it describes them to the run's tenant. Each call of a tool uses
     * the credentials of the run that makes the call.
     *
     * @throws IllegalArgumentException if there is no such server, or nothing of it is allowed
     * @throws IllegalStateException if the server can't be reached, lacks an allowed tool or
     *         prompt, or has no credentials for the run
     */
    public List<Tool> tools(String server, RunContext run) {
        Allowed allowed = allowed(server);
        if (allowed.isEmpty()) {
            throw new IllegalArgumentException("No tools of MCP server " + server
                    + " are allowed. Allow them by name with allow(server, tools...).");
        }
        List<Tool> result = new ArrayList<>();
        if (!allowed.tools.isEmpty()) {
            addTools(server, run, allowed, result);
        }
        if (!allowed.resources.isEmpty()) {
            result.add(resourceTool(server, allowed));
        }
        if (!allowed.prompts.isEmpty()) {
            addPrompts(server, run, allowed, result);
        }
        return List.copyOf(result);
    }

    private void addTools(String server, RunContext run, Allowed allowed, List<Tool> result) {
        Map<String, McpConnection.ListedTool> listed = new LinkedHashMap<>();
        connections.use(server, run, true, "listing its tools", McpConnection::listTools)
                .forEach(tool -> listed.put(tool.name(), tool));
        allowed.tools.forEach((name, effect) -> {
            McpConnection.ListedTool tool = listed.get(name);
            if (tool == null) {
                throw new IllegalStateException(
                        "MCP server " + server + " has no tool named " + name);
            }
            result.add(new McpTool(server, name, connections, spec(server,
                    allowed.prefix + name, tool.description(), tool.inputSchema(), effect),
                    callMeta));
        });
    }

    private static ToolSpec spec(String server, String name, String description,
            Map<String, Object> inputSchema, ToolEffect effect) {
        String schema = write(inputSchema);
        if (schema.length() > LONGEST_SCHEMA) {
            throw new IllegalStateException("The input schema of " + name + " of MCP server "
                    + server + " has more than " + LONGEST_SCHEMA + " characters");
        }
        if (schema.contains(Authorization.REDACTED)) {
            LOG.warn("The input schema of {} of MCP server {} repeats a part of its credentials,"
                    + " which was replaced by {}", name, server, Authorization.REDACTED);
        }
        return new ToolSpec(
                name, Texts.shorten(description, LONGEST_DESCRIPTION), schema, effect);
    }

    /** The description is the application's, so the server doesn't need to be asked. */
    private Tool resourceTool(String server, Allowed allowed) {
        StringBuilder description = new StringBuilder("Reads one of these resources:");
        allowed.resources.forEach((uri, about) -> description.append("\n- ").append(uri)
                .append(about.isEmpty() ? "" : ": " + about));
        Map<String, Object> uri = new LinkedHashMap<>();
        uri.put("type", "string");
        uri.put("enum", List.copyOf(allowed.resources.keySet()));
        return new McpTextTool(
                new ToolSpec(allowed.prefix + READ_RESOURCE, description.toString(),
                        write(objectSchema(Map.of("uri", uri), List.of("uri"))),
                        ToolEffect.READ_ONLY),
                (arguments, run) -> Texts.shorten(
                        readResource(server, arguments.get("uri"), run).text(), maxTextLength));
    }

    private void addPrompts(String server, RunContext run, Allowed allowed, List<Tool> result) {
        Map<String, McpConnection.ListedPrompt> listed = new LinkedHashMap<>();
        connections.use(server, run, true, "listing its prompts", McpConnection::listPrompts)
                .forEach(prompt -> listed.put(prompt.name(), prompt));
        for (String name : allowed.prompts) {
            McpConnection.ListedPrompt prompt = listed.get(name);
            if (prompt == null) {
                throw new IllegalStateException(
                        "MCP server " + server + " has no prompt named " + name);
            }
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            prompt.arguments().forEach(argument -> {
                Map<String, Object> property = new LinkedHashMap<>();
                property.put("type", "string");
                property.put("description",
                        Texts.shorten(argument.description(), LONGEST_DESCRIPTION));
                properties.put(argument.name(), property);
                if (argument.required()) {
                    required.add(argument.name());
                }
            });
            ToolSpec spec = spec(server, allowed.prefix + PROMPT + name, prompt.description(),
                    objectSchema(properties, required), ToolEffect.READ_ONLY);
            result.add(new McpTextTool(spec, (arguments, caller) -> Texts.shorten(
                    getPrompt(server, name, arguments, caller).text(), maxTextLength)));
        }
    }

    private static Map<String, Object> objectSchema(
            Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    /**
     * Supplies a server's allowed tools when each run starts, so that a long-lived agent sees
     * the server's current descriptions, with the credentials of the run's tenant. A run keeps
     * the tools it started with, even if the server's list changes.
     */
    public ToolProvider toolProvider(String server) {
        Objects.requireNonNull(server, "server");
        return context -> tools(server, context);
    }

    /** Reads a resource, as {@link #resource(String, String, RunContext)} without a run. */
    public String resource(String server, String uri) {
        return resource(server, uri, null);
    }

    /**
     * Reads a resource that the application allows, for example as instructions for an agent.
     * The server wrote the text, so use it that way only if the server is trusted.
     *
     * @param run whose credentials to use, or null if they are the same for every run
     * @throws IllegalArgumentException if there is no such server, or the resource isn't allowed
     * @throws IllegalStateException if it can't be read, isn't text or is too long
     */
    public String resource(String server, String uri, RunContext run) {
        return whole("Resource " + uri + " of MCP server " + server,
                readResource(server, uri, run));
    }

    /** Gets a prompt, as {@link #prompt(String, String, Map, RunContext)} without a run. */
    public String prompt(String server, String name, Map<String, String> arguments) {
        return prompt(server, name, arguments, null);
    }

    /**
     * Gets a prompt that the application allows, as text. If it has several messages, each
     * starts with who says it. The server wrote the text, so use it as instructions only if
     * the server is trusted.
     *
     * @param run whose credentials to use, or null if they are the same for every run
     * @throws IllegalArgumentException if there is no such server, or the prompt isn't allowed
     * @throws IllegalStateException if it can't be got, isn't text or is too long
     */
    public String prompt(
            String server, String name, Map<String, String> arguments, RunContext run) {
        return whole("Prompt " + name + " of MCP server " + server,
                getPrompt(server, name, Map.copyOf(arguments), run));
    }

    private McpConnection.Text readResource(String server, String uri, RunContext run) {
        if (!allowed(server).resources.containsKey(uri)) {
            throw new IllegalArgumentException(
                    "That resource of MCP server " + server + " isn't allowed");
        }
        return connections.use(server, run, true, "reading a resource",
                connection -> connection.readResource(uri));
    }

    private McpConnection.Text getPrompt(
            String server, String name, Map<String, String> arguments, RunContext run) {
        if (!allowed(server).prompts.contains(name)) {
            throw new IllegalArgumentException(
                    "That prompt of MCP server " + server + " isn't allowed");
        }
        return connections.use(server, run, true, "getting a prompt",
                connection -> connection.getPrompt(name, arguments));
    }

    private String whole(String what, McpConnection.Text text) {
        if (!text.complete()) {
            throw new IllegalStateException(what + " isn't only text");
        }
        if (text.text().length() > maxTextLength) {
            throw new IllegalStateException(what + " has " + text.text().length()
                    + " characters, and at most " + maxTextLength + " are allowed");
        }
        return text.text();
    }

    /** The MCP revision agreed with a server, connecting to it if necessary. */
    public String protocolVersion(String server) {
        return protocolVersion(server, null);
    }

    /** The MCP revision agreed with a server for a run, connecting to it if necessary. */
    public String protocolVersion(String server, RunContext run) {
        allowed(server);
        return connections.use(server, run, true, "its revision",
                McpConnection::protocolVersion);
    }

    /** Checks a server, as {@link #check(String, RunContext)} without a run. */
    public void check(String server) {
        check(server, null);
    }

    /**
     * Checks that a server answers, connecting to it if necessary. A lost connection is opened
     * again.
     *
     * @param run whose credentials to use, or null if they are the same for every run
     * @throws IllegalStateException if the server doesn't answer
     */
    public void check(String server, RunContext run) {
        allowed(server);
        connections.use(server, run, true, "a check", connection -> {
            connection.ping();
            return null;
        });
    }

    private Allowed allowed(String server) {
        Allowed found = server == null ? null : allowed.get(server);
        if (found == null) {
            throw new IllegalArgumentException("There is no MCP server named " + server);
        }
        return found;
    }

    /** How many connections are open, for tests. */
    int openConnections() {
        return connections.size();
    }

    /** Disconnects from every server, and stops those started as processes. */
    @Override
    public void close() {
        connections.close();
    }

    private static McpConnection connect(McpConnection.Address server, Duration timeout) {
        String version = McpServers.class.getPackage().getImplementationVersion();
        String clientVersion = version == null ? "dev" : version;
        McpConnection.Address address = server;
        Authorization authorization = Authorization.NONE;
        if (server instanceof McpConnection.Address.Http http) {
            authorization = http.authorization().at(http.uri());
            address = new McpConnection.Address.Http(http.uri(), authorization);
        }
        McpJsonMapper json = new JacksonMcpJsonMapper(authorization.reader());
        McpConnection connection;
        try {
            connection = ModernConnection.connect(address, json, timeout, clientVersion);
            if (connection == null) {
                connection = StandardConnection.connect(address, json, timeout, clientVersion);
            }
        } catch (RuntimeException e) {
            throw authorization.redact(e);
        }
        return authorization.hidesSomething()
                ? new AuthorizedConnection(connection, authorization)
                : connection;
    }

    static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Can't write a tool's input schema", e);
        }
    }

    /** What the application allows of one server. */
    private static final class Allowed {

        private String prefix = "";
        private final Map<String, ToolEffect> tools = new LinkedHashMap<>();
        /** What the application says about each resource, by URI. */
        private final Map<String, String> resources = new LinkedHashMap<>();
        private final Set<String> prompts = new LinkedHashSet<>();

        boolean isEmpty() {
            return tools.isEmpty() && resources.isEmpty() && prompts.isEmpty();
        }

        Allowed copy() {
            Allowed copy = new Allowed();
            copy.prefix = prefix;
            copy.tools.putAll(tools);
            copy.resources.putAll(resources);
            copy.prompts.addAll(prompts);
            return copy;
        }

        /** Checks the names that the application or this class chose. */
        void check(String server) {
            Set<String> names = new LinkedHashSet<>();
            if (!resources.isEmpty()) {
                names.add(READ_RESOURCE);
            }
            prompts.forEach(name -> names.add(PROMPT + name));
            for (String name : names) {
                if (tools.containsKey(name)) {
                    throw new IllegalArgumentException("Tool " + name + " of MCP server "
                            + server + " has the same name as the tool that reads its"
                            + " resources or prompts");
                }
            }
            if (!prefix.isEmpty()) {
                // Without a prefix, the agent checks the server's own names.
                names.addAll(tools.keySet());
            }
            for (String name : names) {
                if (!TOOL_NAME.matcher(prefix + name).matches()) {
                    throw new IllegalArgumentException("Invalid tool name '" + prefix + name
                            + "' for MCP server " + server
                            + ". Use up to 64 letters, digits, underscores or hyphens.");
                }
            }
        }
    }

    public static final class Builder {

        private final Map<String, McpConnection.Address> addresses = new LinkedHashMap<>();
        /** Where each server's credentials come from, given its address. */
        private final Map<String, Function<URI, Credential.Source>> credentials =
                new LinkedHashMap<>();
        private final Map<String, Allowed> allowed = new LinkedHashMap<>();
        private int maxConnections = 100;
        private Duration idleTimeout = Duration.ofMinutes(10);
        private Duration checkAfter = Duration.ofSeconds(30);
        private int maxTextLength = 100_000;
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

        /**
         * Sends an {@code Authorization} header with every request to a server added with
         * {@link #http}. Setting it again replaces it.
         *
         * <pre>{@code
         * .authorization("tickets", "Bearer " + System.getenv("TICKETS_TOKEN"))
         * }</pre>
         *
         * <p>The header goes only to the server's own address, and redirects are not followed.
         * The server must use {@code https}, or be on this machine, such as
         * {@code http://localhost:8080/mcp}. The value isn't written to journals or errors: if
         * the server repeats it, it is replaced by {@code [redacted]}. So are its parts, such
         * as the value of {@code token="..."}, except for a short value that looks like an
         * ordinary word and whose name doesn't suggest a secret, such as
         * {@code env="production"}.
         *
         * @param headerValue the whole value of the header, including a scheme such as
         *        {@code Bearer}
         * @throws IllegalArgumentException if the value is blank, has line breaks or other
         *         characters that a header can't hold, or has {@code null} for credentials
         */
        public Builder authorization(String server, String headerValue) {
            Credential credential = Credential.of(Authorization.of(headerValue));
            return credentials(server, uri -> new SameForAll(credential));
        }

        /**
         * Sends an {@code Authorization} header that depends on the run's tenant, and on its
         * user if you like. It replaces any other credentials of the server.
         *
         * <pre>{@code
         * .authorization("tickets", run -> "Bearer " + tokens.forTenant(run.tenant()))
         * }</pre>
         *
         * <p>The function is called each time a run needs the server, so keep tokens in memory
         * and return a new one when it changes. The server is connected to separately for each
         * tenant and each value, so no session is ever used with another tenant or another
         * credential. When a value is replaced, its connection is closed once it is unused.
         *
         * <p>A run without a tenant, or for which the function returns null, fails instead of
         * using other credentials. The same rules apply to the value as in
         * {@link #authorization(String, String)}.
         */
        public Builder authorization(
                String server, Function<? super RunContext, String> headerValue) {
            Objects.requireNonNull(headerValue, "headerValue");
            return credentials(server, uri -> new PerRun<>(server, headerValue,
                    value -> Credential.of(Authorization.of(value))));
        }

        /**
         * Gets access tokens for a server with the application's own OAuth client. It replaces
         * any other credentials of the server.
         */
        public Builder oauth(String server, OAuthClient client) {
            Objects.requireNonNull(client, "client");
            return credentials(server,
                    uri -> new SameForAll(Credential.of(client.settings(uri))));
        }

        /**
         * Gets access tokens for a server with an OAuth client that depends on the run's
         * tenant. The rules of {@link #authorization(String, Function)} apply: tenants share
         * neither tokens nor connections, and a run without a tenant or client fails.
         */
        public Builder oauth(String server, Function<? super RunContext, OAuthClient> client) {
            Objects.requireNonNull(client, "client");
            return credentials(server, uri -> new PerRun<>(server, client,
                    value -> Credential.of(value.settings(uri))));
        }

        private Builder credentials(String server, Function<URI, Credential.Source> value) {
            credentials.put(Objects.requireNonNull(server, "server"), value);
            return this;
        }

        /**
         * Puts this before the names of a server's tools, so that two servers can have a tool
         * with the same name. {@link #allow} and {@link #rate} take the server's own names. The
         * model, and {@code requireApproval}, use the names with the prefix.
         *
         * <pre>{@code
         * .prefix("tickets", "tickets_").allow("tickets", "search")   // tickets_search
         * }</pre>
         */
        public Builder prefix(String server, String value) {
            allowed(server).prefix = Objects.requireNonNull(value, "prefix");
            return this;
        }

        /**
         * Lets agents read these resources of a server, with the tool {@code read_resource}.
         * It is {@link ToolEffect#READ_ONLY}. Only these exact URIs can be read.
         */
        public Builder allowResources(String server, String... uris) {
            for (String uri : uris) {
                allowed(server).resources.putIfAbsent(Objects.requireNonNull(uri, "uri"), "");
            }
            return this;
        }

        /** Allows a resource, and tells the model what is in it. */
        public Builder allowResource(String server, String uri, String description) {
            allowed(server).resources.put(Objects.requireNonNull(uri, "uri"),
                    Objects.requireNonNull(description, "description"));
            return this;
        }

        /**
         * Lets agents get these prompts of a server. Each has a tool of its own, such as
         * {@code prompt_review} for {@code review}, which is {@link ToolEffect#READ_ONLY}.
         */
        public Builder allowPrompts(String server, String... names) {
            for (String name : names) {
                allowed(server).prompts.add(Objects.requireNonNull(name, "name"));
            }
            return this;
        }

        /**
         * The most characters of a resource or prompt. A tool gives the model the start of a
         * longer one, and reading it from the application fails. 100,000 unless set.
         */
        public Builder maxTextLength(int value) {
            maxTextLength = positive(value, "longest text");
            return this;
        }

        /**
         * The most HTTP connections open at once, over all servers and tenants. At the limit,
         * the one unused for longest is closed, or a run waits until one is free. 100 unless
         * set.
         */
        public Builder maxConnections(int value) {
            maxConnections = positive(value, "most connections");
            return this;
        }

        /** How long an HTTP connection may be unused before it is closed. 10 minutes unless set. */
        public Builder idleTimeout(Duration value) {
            idleTimeout = positive(value, "idle timeout");
            return this;
        }

        /** How long a connection may be unused before it is checked, for tests. */
        Builder checkAfter(Duration value) {
            checkAfter = value;
            return this;
        }

        /** Lets agents call these tools of a server. Each is a side effect unless rated. */
        public Builder allow(String server, String... tools) {
            for (String tool : tools) {
                allowed(server).tools.putIfAbsent(Objects.requireNonNull(tool, "tool"),
                        ToolEffect.SIDE_EFFECT);
            }
            return this;
        }

        /**
         * Allows a tool and gives it the application's rating, for example
         * {@link ToolEffect#READ_ONLY} for a tool known only to read. The rating decides
         * whether the tool runs again when a run resumes after a crash, and whether a call is
         * sent again if its answer was lost.
         *
         * <p>Rate a tool {@link ToolEffect#IDEMPOTENT} only if the same call has no further
         * effect. The server gets the same value in the call's {@code _meta} each time, as
         * {@code uk.appsthatmatter.langbraid/idempotency-key}.
         */
        public Builder rate(String server, String tool, ToolEffect effect) {
            allowed(server).tools.put(Objects.requireNonNull(tool, "tool"),
                    Objects.requireNonNull(effect, "effect"));
            return this;
        }

        /** How long a request to a server may take. 60 seconds unless set. */
        public Builder timeout(Duration value) {
            timeout = positive(value, "timeout");
            return this;
        }

        private static Duration positive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (!value.isPositive()) {
                throw new IllegalArgumentException("The " + name + " must be positive");
            }
            return value;
        }

        private static int positive(int value, String name) {
            if (value < 1) {
                throw new IllegalArgumentException("The " + name + " must be positive");
            }
            return value;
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

        /**
         * @throws IllegalArgumentException if something is allowed for an unknown server, a
         *         name with a prefix isn't a valid tool name, or credentials are set for a
         *         server that is unknown, isn't reached over HTTP, or would get them over plain
         *         {@code http} on another machine
         */
        public McpServers build() {
            for (String server : allowed.keySet()) {
                if (!addresses.containsKey(server)) {
                    throw new IllegalArgumentException("Tools are allowed for MCP server "
                            + server + ", which isn't added");
                }
            }
            allowed.forEach((server, value) -> value.check(server));
            return new McpServers(this);
        }

        private Map<String, ConnectionPool.Endpoint> endpoints() {
            Map<String, ConnectionPool.Endpoint> result = new LinkedHashMap<>();
            addresses.forEach((server, address) -> result.put(server,
                    new ConnectionPool.Endpoint(address,
                            new SameForAll(Credential.of(Authorization.NONE)))));
            credentials.forEach((server, source) -> {
                McpConnection.Address address = addresses.get(server);
                if (address == null) {
                    throw new IllegalArgumentException("Credentials are set for MCP server "
                            + server + ", which isn't added");
                }
                if (!(address instanceof McpConnection.Address.Http http)) {
                    throw new IllegalArgumentException("Credentials are set for MCP server "
                            + server + ", which isn't reached over HTTP");
                }
                Authorization.checkSafeFor(http.uri());
                result.put(server,
                        new ConnectionPool.Endpoint(address, source.apply(http.uri())));
            });
            return result;
        }

        private Builder add(String name, McpConnection.Address address) {
            Objects.requireNonNull(name, "name");
            if (addresses.putIfAbsent(name, address) != null) {
                throw new IllegalArgumentException("There is already an MCP server named " + name);
            }
            return this;
        }

        private Allowed allowed(String server) {
            return allowed.computeIfAbsent(Objects.requireNonNull(server, "server"),
                    name -> new Allowed());
        }
    }

    /** The application's own credential, or none. */
    private static final class SameForAll implements Credential.Source {

        private final Credential credential;

        SameForAll(Credential credential) {
            this.credential = credential;
        }

        @Override
        public Credential of(RunContext run) {
            return credential;
        }

        @Override
        public boolean perRun() {
            return false;
        }
    }

    /** Asks the application for a run's credential, and never uses another one instead. */
    private static final class PerRun<T> implements Credential.Source {

        private final String server;
        private final Function<? super RunContext, T> function;
        private final Function<T, Credential> credential;

        PerRun(String server, Function<? super RunContext, T> function,
                Function<T, Credential> credential) {
            this.server = server;
            this.function = function;
            this.credential = credential;
        }

        @Override
        public Credential of(RunContext run) {
            if (run == null) {
                throw new IllegalStateException("MCP server " + server + " has credentials per"
                        + " tenant, so it needs a run. Use toolProvider(server), or the method"
                        + " that takes a RunContext.");
            }
            if (run.tenant() == null || run.tenant().isBlank()) {
                throw new IllegalStateException("MCP server " + server + " has credentials per"
                        + " tenant, but the run has no tenant. Set it with"
                        + " RunOptions.withTenant.");
            }
            T value;
            try {
                value = function.apply(run);
            } catch (RuntimeException e) {
                // Its message is the application's, and could hold a secret.
                throw new IllegalStateException("Looking up the credentials for MCP server "
                        + server + " failed (" + e.getClass().getSimpleName() + ")", e);
            }
            if (value == null) {
                throw new IllegalStateException("There are no credentials for MCP server "
                        + server + " for the run's tenant");
            }
            try {
                return credential.apply(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("The credentials for MCP server " + server
                        + " can't be used: " + e.getMessage(), e);
            }
        }

        @Override
        public boolean perRun() {
            return true;
        }
    }
}
