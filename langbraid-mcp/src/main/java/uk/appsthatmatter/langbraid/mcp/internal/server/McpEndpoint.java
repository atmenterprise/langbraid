// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Request;

/**
 * MCP's streamable HTTP transport, for the JDK's HTTP server. Each request is authenticated and
 * answered on its own, with one JSON message: there are no sessions and no event streams, which
 * the transport leaves to the server.
 */
public final class McpEndpoint {

    public static final String PATH = "/mcp";

    private static final Logger LOG = LoggerFactory.getLogger(McpEndpoint.class);
    private static final int MAX_BODY = 1 << 20;
    private static final String VERSION_HEADER = "MCP-Protocol-Version";

    private final RunTools tools;
    private final Authenticator authenticator;
    private final Set<String> hosts;
    private final Set<String> origins;
    private final McpJsonMapper json = new JacksonMcpJsonMapper(new ObjectMapper());
    private final StandardProtocol standard;
    private final ModernProtocol modern;

    /**
     * @param hosts the host names, without ports, that requests may be sent to. Empty for any.
     * @param origins the web origins that requests may come from
     */
    public McpEndpoint(RunTools tools, Authenticator authenticator, Set<String> hosts,
            Set<String> origins, String version) {
        this.tools = tools;
        this.authenticator = authenticator;
        this.hosts = Set.copyOf(hosts);
        this.origins = Set.copyOf(origins);
        this.standard = new StandardProtocol(tools, json, version);
        this.modern = new ModernProtocol(tools, json, version);
    }

    /** The names of the local machine, as a Host header gives them, and the address bound to. */
    public static Set<String> localHosts(InetAddress bound) {
        Set<String> names = new HashSet<>(Set.of("localhost", "127.0.0.1", "[::1]"));
        names.add(literal(bound));
        return names;
    }

    /** An address as URLs write it. */
    public static String literal(InetAddress address) {
        String text = address.getHostAddress();
        return text.contains(":") ? "[" + text + "]" : text;
    }

    public void close() {
        standard.stop();
    }

    public void handle(HttpExchange exchange) {
        // Not try-with-resources: an error is sent before the exchange closes.
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            send(exchange, answer(exchange));
        } catch (IOException e) {
            // The client went away. A run never depends on its connection.
        } catch (RuntimeException e) {
            LOG.warn("An MCP request failed", e);
            try {
                send(exchange, Answer.error(500, null, -32603, "Internal error"));
            } catch (IOException | RuntimeException sending) {
                // The answer had begun, or the client went away.
            }
        } finally {
            exchange.close();
        }
    }

    private Answer answer(HttpExchange exchange) throws IOException {
        Headers headers = exchange.getRequestHeaders();
        // A web page can make a browser send requests to a name it controls that resolves to
        // this machine. The Host and Origin headers give them away.
        List<String> origin = headers.getOrDefault("Origin", List.of());
        if (origin.size() > 1 || !origins.containsAll(origin)) {
            return refuse(403, "Requests from this origin are not allowed");
        }
        List<String> host = headers.getOrDefault("Host", List.of());
        if (!hosts.isEmpty() && (host.size() != 1 || !hosts.contains(name(host.getFirst())))) {
            return refuse(421, "This server doesn't answer to that host name");
        }
        if (!origin.isEmpty()) {
            allow(origin.getFirst(), exchange);
            if (exchange.getRequestMethod().equals("OPTIONS")) {
                // The browser asks whether the page may send a request. It never sends
                // credentials with that, and learns nothing else.
                return new Answer(204, null);
            }
        }
        // The only place where a user comes from.
        Request request = new Request(exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(), headers, exchange.getRemoteAddress());
        String user = authenticator.authenticate(request);
        if (user == null || user.isBlank()) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            return refuse(401, "Authenticate first");
        }
        Caller caller = new Caller(request, user);
        if (!request.path().equals(PATH)) {
            return refuse(404, "Not found");
        }
        if (!request.method().equals("POST")) {
            // GET would open a stream of the server's own messages, and DELETE end a session.
            exchange.getResponseHeaders().set("Allow", "POST");
            return refuse(405, "Use POST");
        }
        String type = headers.getFirst("Content-Type");
        if (type == null
                || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            return refuse(415, "Send Content-Type: application/json");
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            return refuse(413, "The body is over 1 MiB");
        }
        return dispatch(caller, headers, new String(body, StandardCharsets.UTF_8));
    }

    /** Lets a page of this origin, which is an allowed one, send requests and read answers. */
    private static void allow(String origin, HttpExchange exchange) {
        Headers response = exchange.getResponseHeaders();
        response.set("Access-Control-Allow-Origin", origin);
        response.set("Vary", "Origin");
        response.set("Access-Control-Expose-Headers", "WWW-Authenticate");
        response.set("Access-Control-Allow-Methods", "POST");
        String asked = exchange.getRequestHeaders().getFirst("Access-Control-Request-Headers");
        if (asked != null) {
            response.set("Access-Control-Allow-Headers", asked);
        }
    }

    private Answer dispatch(Caller caller, Headers headers, String body) {
        Object message;
        try {
            message = json.readValue(body, Object.class);
        } catch (IOException e) {
            return Answer.error(400, null, -32700, "The body is not JSON");
        }
        if (!(message instanceof Map<?, ?> fields) || !"2.0".equals(fields.get("jsonrpc"))
                || !(fields.get("method") instanceof String method)) {
            return refuse(400, "Send one JSON-RPC request or notification");
        }
        if (!fields.containsKey("id")) {
            // None changes anything here. Even a host that cancels its request leaves the run
            // going: cancel_run stops it.
            return new Answer(202, null);
        }
        Object id = fields.get("id");
        if (!(id instanceof String || id instanceof Integer || id instanceof Long)) {
            return refuse(400, "A request's ID is a string or an integer");
        }
        Object params = fields.get("params");
        if (method.equals("tools/call") && !(params instanceof Map<?, ?> call
                && call.get("name") instanceof String name && tools.isOffered(caller, name))) {
            // The same for a tool that doesn't exist and one that the user may not use.
            return Answer.error(ModernProtocol.isSpokenIn(params) ? 400 : 200, id,
                    Answer.INVALID_PARAMS, "Unknown tool");
        }
        if (ModernProtocol.isSpokenIn(params)) {
            return modern.handle(caller, new Accessor(headers), id, method, params);
        }
        String version = headers.getFirst(VERSION_HEADER);
        if (version != null && !method.equals("initialize")
                && !standard.protocolVersions().contains(version)) {
            return Answer.error(400, id, Answer.INVALID_REQUEST, "Unsupported protocol version");
        }
        return standard.handle(caller, id, method, params);
    }

    private void send(HttpExchange exchange, Answer answer) throws IOException {
        if (answer.body() == null) {
            exchange.sendResponseHeaders(answer.status(), -1);
            return;
        }
        byte[] bytes = json.writeValueAsBytes(answer.body());
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(answer.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Answer refuse(int status, String message) {
        return Answer.error(status, null, Answer.INVALID_REQUEST, message);
    }

    /** The name in a Host header, without the port. */
    private static String name(String host) {
        return host.replaceFirst(":\\d*$", "").toLowerCase(Locale.ROOT);
    }

    private record Accessor(Headers headers) implements HeaderAccessor {

        @Override
        public List<String> getHeader(String name) {
            return headers.getOrDefault(name, List.of());
        }

        @Override
        public List<String> getHeaderNames() {
            return List.copyOf(headers.keySet());
        }
    }
}
