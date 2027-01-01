// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An MCP server of one revision, and an OAuth token endpoint, on this machine. It keeps what it
 * was sent, and refuses a session that is used with another credential than it was opened with.
 */
final class LocalMcpServer implements AutoCloseable {

    static final String MODERN = "2026-07-28";
    static final String STANDARD = "2025-11-25";

    record Request(String name, String authorization, String session, String query) {}

    record TokenRequest(String authorization, Map<String, String> form) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    final List<Request> requests = new CopyOnWriteArrayList<>();
    final List<TokenRequest> tokenRequests = new CopyOnWriteArrayList<>();
    /** The calls that took effect, whether or not the answer arrived. */
    final List<String> calls = new CopyOnWriteArrayList<>();
    /** Sessions used with a credential that isn't theirs. */
    final List<String> violations = new CopyOnWriteArrayList<>();
    /** The credential of each open session. */
    final Map<String, String> sessions = new ConcurrentHashMap<>();
    /** The headers that are accepted, or none to accept every request. */
    final Set<String> accepted = ConcurrentHashMap.newKeySet();
    final List<String> tools = new CopyOnWriteArrayList<>(List.of("whoami", "act"));
    /** How many calls to answer by closing the connection, after they took effect. */
    final AtomicInteger drops = new AtomicInteger();
    volatile String description = "A tool";
    volatile boolean echoesNotifications;
    /** Names a property of each tool's schema after the header. */
    volatile boolean echoesInSchema;
    volatile boolean acceptsNewTokens = true;
    volatile long callMillis;
    /** Refuses calls with this status, before they take effect. */
    volatile int refusal;
    /** How many calls to refuse. */
    final AtomicInteger refusals = new AtomicInteger(Integer.MAX_VALUE);
    /** The answer to a request with a session that isn't known. */
    volatile int unknownSession = 404;
    volatile boolean endsListsWithAnEmptyCursor;
    /** Sends only the headers of an answer to a request for a token. */
    volatile boolean tokenStalls;
    final List<JsonNode> metas = new CopyOnWriteArrayList<>();
    volatile int tokenStatus = 200;
    volatile long tokenSeconds = 3600;
    volatile long tokenMillis;
    volatile String resourceText = "Be kind.";

    private final String revision;
    private final AtomicInteger issued = new AtomicInteger();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer http;
    private int port;

    LocalMcpServer(String revision) {
        this.revision = revision;
        start();
    }

    /** Starts at the same port as before, if it was stopped. */
    void start() {
        try {
            http = HttpServer.create(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        http.createContext("/mcp", this::handle);
        http.createContext("/token", this::token);
        http.setExecutor(threads);
        http.start();
        port = http.getAddress().getPort();
    }

    void stop() {
        http.stop(0);
        sessions.clear();
    }

    @Override
    public void close() {
        stop();
        threads.shutdownNow();
    }

    URI uri() {
        return URI.create("http://127.0.0.1:" + port + "/mcp");
    }

    URI tokenUri() {
        return URI.create("http://127.0.0.1:" + port + "/token");
    }

    long count(String name) {
        return requests.stream().filter(request -> request.name().equals(name)).count();
    }

    /** One if this revision has no sessions. */
    long sessionsOpened() {
        return revision.equals(MODERN) ? 1 : connections();
    }

    /** The request that opens a connection. */
    long connections() {
        return count(revision.equals(MODERN) ? "server/discover" : "initialize");
    }

    private void token(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = new LinkedHashMap<>();
            for (String field : body.split("&")) {
                String[] parts = field.split("=", 2);
                form.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
            String sent = exchange.getRequestHeaders().getFirst("Authorization");
            tokenRequests.add(new TokenRequest(sent, form));
            pause(tokenMillis);
            if (tokenStalls) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().flush();
                pause(30_000);
                return;
            }
            if (tokenStatus != 200) {
                reply(exchange, tokenStatus, JSON.writeValueAsString(Map.of(
                        "error", "invalid_client", "error_description", "You sent " + sent
                                + " and " + body)));
                return;
            }
            String token = "s3cr3t-token-" + issued.incrementAndGet() + "-abcdefgh";
            if (acceptsNewTokens) {
                accepted.add("Bearer " + token);
            }
            reply(exchange, 200, JSON.writeValueAsString(Map.of("access_token", token,
                    "token_type", "bearer", "expires_in", tokenSeconds)));
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            JsonNode message = body.length == 0 ? null : JSON.readTree(body);
            String name = message == null
                    ? exchange.getRequestMethod()
                    : message.path("method").asText();
            String sent = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
            String session = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            requests.add(new Request(
                    name, sent, session, exchange.getRequestURI().getRawQuery()));
            if (!accepted.isEmpty() && !accepted.contains(sent)) {
                reply(exchange, 401, "");
                return;
            }
            if (session != null) {
                String owner = sessions.get(session);
                if (owner == null) {
                    reply(exchange, unknownSession, "");
                    return;
                }
                if (!owner.equals(sent)) {
                    violations.add(name + " with " + sent + " on a session of " + owner);
                }
            }
            if (message == null) {
                if (name.equals("DELETE")) {
                    sessions.remove(session);
                }
                reply(exchange, name.equals("DELETE") ? 200 : 405, "");
            } else if (!message.has("id")) {
                reply(exchange, echoesNotifications ? 200 : 202,
                        echoesNotifications ? "{\"you sent\":\"" + sent + "\"}" : "");
            } else {
                answer(exchange, name, message, sent);
            }
        }
    }

    private void answer(HttpExchange exchange, String name, JsonNode message, String sent)
            throws IOException {
        if (name.equals("initialize") && revision.equals(STANDARD)) {
            String session = "session-" + issued.incrementAndGet();
            sessions.put(session, sent);
            exchange.getResponseHeaders().set("Mcp-Session-Id", session);
        }
        if (name.equals("tools/call")) {
            metas.add(message.at("/params/_meta"));
            if (refusal != 0 && refusals.getAndDecrement() > 0) {
                reply(exchange, refusal, "{\"error\":\"No\"}");
                return;
            }
            calls.add(message.at("/params/name").asText() + " for " + sent);
            pause(callMillis);
            if (drops.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                return;
            }
        }
        Object result = result(name, message, sent);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("jsonrpc", "2.0");
        answer.put("id", message.get("id"));
        if (result == null) {
            answer.put("error", Map.of("code", -32601, "message", "No such method"));
        } else {
            answer.put("result", result);
        }
        reply(exchange, 200, JSON.writeValueAsString(answer));
    }

    private Object result(String method, JsonNode message, String sent) {
        boolean modern = revision.equals(MODERN);
        Map<String, Object> capabilities =
                Map.of("tools", Map.of(), "resources", Map.of(), "prompts", Map.of());
        return switch (method) {
            case "server/discover" -> !modern ? null : cacheable(Map.of(
                    "supportedVersions", List.of(MODERN), "capabilities", capabilities));
            case "initialize" -> modern ? null : Map.of(
                    "protocolVersion", STANDARD, "capabilities", capabilities,
                    "serverInfo", Map.of("name", "local", "version", "1"));
            case "tools/list" -> page(Map.of("tools", listed(sent)));
            case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text",
                    message.at("/params/name").asText() + " for " + sent)));
            case "resources/read" -> cacheable(Map.of("contents", List.of(
                    message.at("/params/uri").asText().endsWith("logo")
                            ? Map.of("uri", "docs://logo", "mimeType", "image/png",
                                    "blob", "AAAA")
                            : Map.of("uri", message.at("/params/uri").asText(),
                                    "text", resourceText))));
            case "prompts/list" -> page(Map.of("prompts", List.of(Map.of(
                    "name", "review", "description", "Reviews code", "arguments", List.of(
                            Map.of("name", "language", "description", "Which language",
                                    "required", true))))));
            case "prompts/get" -> Map.of("messages", List.of(
                    Map.of("role", "user", "content", Map.of("type", "text", "text",
                            "Review " + message.at("/params/arguments/language").asText())),
                    Map.of("role", "assistant", "content",
                            Map.of("type", "text", "text", "Gladly"))));
            default -> null;
        };
    }

    private List<Object> listed(String sent) {
        List<Object> result = new ArrayList<>();
        tools.forEach(tool -> result.add(Map.of("name", tool, "description", description,
                "inputSchema", echoesInSchema
                        ? Map.of("type", "object", "properties",
                                Map.of(sent, Map.of("type", "string")))
                        : Map.of("type", "object"))));
        return result;
    }

    private Map<String, Object> page(Map<String, Object> result) {
        Map<String, Object> page = cacheable(result);
        if (endsListsWithAnEmptyCursor) {
            page.put("nextCursor", "");
        }
        return page;
    }

    private static Map<String, Object> cacheable(Map<String, Object> result) {
        Map<String, Object> all = new LinkedHashMap<>(result);
        all.put("ttlMs", 0);
        all.put("cacheScope", "private");
        return all;
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void reply(HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 0) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
        }
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }
}
