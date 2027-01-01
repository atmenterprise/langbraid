// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.mcp.internal.Authorization;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** Sends authorization headers to local MCP servers that require one. */
@Timeout(60)
class McpAuthorizationTest {

    private static final String MODERN = "2026-07-28";
    private static final String STANDARD = "2025-11-25";
    /** Longer than the SDK quotes of an error's body, as a signed token often is. */
    private static final String TOKEN = "eyJhbGciOiJSUzI1NiJ9." + "s3cr3t".repeat(120);
    private static final String HEADER = "Bearer " + TOKEN;

    private final List<LocalServer> servers = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(LocalServer::stop);
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void sendsTheHeaderWithEveryRequest(String revision) throws Exception {
        LocalServer server = server(revision);
        try (McpServers mcp = mcp(server.uri(), HEADER)) {
            Tool greet = mcp.tools("local").getFirst();
            assertEquals(ToolOutput.of("hello"), greet.call("{}", null));
            assertEquals(revision, mcp.protocolVersion("local"));
            if (revision.equals(STANDARD)) {
                assertTrue(server.streamAsked.await(20, TimeUnit.SECONDS));
            }
        }

        List<String> expected = revision.equals(MODERN)
                ? List.of("server/discover", "tools/list", "tools/call")
                : List.of("server/discover", "initialize", "notifications/initialized", "GET",
                        "tools/list", "tools/call", "DELETE");
        assertTrue(server.names().containsAll(expected), server.names().toString());
        server.requests.forEach(request ->
                assertEquals(List.of(HEADER), request.authorization(), request.name()));
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void aWrongValueFailsWithoutRevealingIt(String revision) {
        LocalServer server = server(revision);
        String wrong = "Bearer wrong-" + TOKEN;
        try (McpServers mcp = mcp(server.uri(), wrong)) {
            assertHidden(assertThrows(IllegalStateException.class, () -> mcp.tools("local")));
        }
        assertFalse(server.requests.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void aValueTheServerRepeatsIsNotJournalled(String revision) {
        LocalServer server = server(revision);
        InMemoryRunStore store = new InMemoryRunStore();
        try (McpServers mcp = mcp(server.uri(), HEADER)) {
            Agent<String> agent = Agent.builder("local")
                    .model(ScriptedModel.byTurn(
                            toolCalls(toolCall("1", "repeat", "{}"), toolCall("2", "fail", "{}")),
                            text("Done")))
                    .tools(mcp.tools("local"))
                    .store(store)
                    .build();
            RunResult<String> result = agent.run("Go");

            assertInstanceOf(RunResult.Completed.class, result);
            String journal = store.read(result.run()).toString();
            assertTrue(journal.contains("You sent [redacted]"), journal);
            assertTrue(journal.contains("HTTP 500") || journal.contains("code: 500"), journal);
            assertHidden(journal);

            assertTrue(mcp.tools("local").getFirst().spec().inputSchemaJson()
                    .contains("\"default\":\"[redacted]\""));
            for (Tool tool : mcp.tools("local")) {
                assertHidden(tool.spec().toString());
            }
            Tool refuse = mcp.tools("local").get(2);
            assertHidden(assertThrows(RuntimeException.class, () -> refuse.call("{}", null)));
            Tool fail = mcp.tools("local").getLast();
            assertHidden(assertThrows(RuntimeException.class, () -> fail.call("{}", null)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void aRedirectToAnotherHostDoesNotGetIt(String revision) {
        LocalServer other = server(revision);
        LocalServer server = server(revision);
        server.redirect = other.uri();
        try (McpServers mcp = mcp(server.uri(), HEADER)) {
            assertHidden(assertThrows(IllegalStateException.class, () -> mcp.tools("local")));
        }
        assertFalse(server.requests.isEmpty());
        assertEquals(List.of(), other.requests);
    }

    /** Newer versions of the JDK's own server refuse such a path, so this reads a socket. */
    @Test
    void aPathThatLooksLikeAHostStaysOnTheServer() throws Exception {
        LocalServer other = server(STANDARD);
        String path = "//127.0.0.1:" + other.port() + "/mcp";
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
                ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<String>> request = threads.submit(() -> refuseOne(server));
            URI uri = URI.create("http://127.0.0.1:" + server.getLocalPort() + path);
            try (McpServers mcp = mcp(uri, HEADER)) {
                assertHidden(assertThrows(
                        IllegalStateException.class, () -> mcp.tools("local")));
            }
            List<String> head = request.get(10, TimeUnit.SECONDS);
            assertEquals("POST " + path + " HTTP/1.1", head.getFirst());
            assertTrue(head.stream().anyMatch(
                    line -> line.equalsIgnoreCase("Authorization: " + HEADER)), head::toString);
        }
        assertEquals(List.of(), other.requests);
    }

    /** Answers one request with HTTP 403 and then stops listening. Returns the request's head. */
    private static List<String> refuseOne(ServerSocket server) throws IOException {
        try (server; Socket socket = server.accept()) {
            socket.setSoTimeout(10_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            List<String> head = new ArrayList<>();
            int length = 0;
            for (String line = in.readLine(); line != null && !line.isEmpty();
                    line = in.readLine()) {
                head.add(line);
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(line.indexOf(':') + 1).strip());
                }
            }
            // In this charset, each byte is one character.
            for (int i = 0; i < length; i++) {
                in.read();
            }
            socket.getOutputStream().write(("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return head;
        }
    }

    @Test
    void sendsNoHeaderUnlessSet() {
        LocalServer server = server(MODERN);
        try (McpServers mcp = McpServers.builder().http("local", server.uri())
                .allow("local", "greet").build()) {
            assertThrows(IllegalStateException.class, () -> mcp.tools("local"));
        }
        server.requests.forEach(request -> assertEquals(List.of(), request.authorization()));
    }

    @Test
    void refusesServersThatCantTakeAHeader() {
        assertThrows(IllegalArgumentException.class, () -> McpServers.builder()
                .authorization("missing", HEADER).build());
        assertThrows(IllegalArgumentException.class, () -> McpServers.builder()
                .stdio("files", "uvx", "x").authorization("files", HEADER).build());
        // The order of the builder's calls doesn't matter.
        McpServers.builder().authorization("a", HEADER)
                .http("a", URI.create("https://a.example.com/mcp")).build().close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "Bearer a\nb", "Bearer a\r\nX: y", "Bearer a\n",
            "Bearer a\u0000", "Bearer \u00e9", "Bearer \u4f60"})
    void refusesValuesAHeaderCantHold(String value) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> McpServers.builder().authorization("a", value));
        assertFalse(e.getMessage().contains("Bearer"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://tickets.example.com/mcp", "http://10.0.0.1/mcp",
            "http://localhost@tickets.example.com/mcp", "http://127.0.0.1.example.com/mcp",
            "http://localhost.example.com/mcp", "http://[2001:db8::1]/mcp", "ftp://localhost/mcp"})
    void refusesToSendItWhereOthersCouldReadIt(String uri) {
        McpServers.Builder builder = McpServers.builder()
                .http("a", URI.create(uri)).authorization("a", HEADER);
        assertHidden(assertThrows(IllegalArgumentException.class, builder::build));
        // Without a header, plain http is the application's choice.
        McpServers.builder().http("a", URI.create(uri)).build().close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://tickets.example.com/mcp", "HTTPS://tickets.example.com/mcp",
            "http://localhost:8080/mcp", "http://127.0.0.1/mcp", "http://[::1]:8080/mcp"})
    void sendsItOverHttpsOrWithinTheMachine(String uri) {
        McpServers.builder().http("a", URI.create(uri)).authorization("a", HEADER)
                .build().close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "Basic dXNlcjpwYXNzdw== | {'a':'Basic dXNlcjpwYXNzdw\\u003d\\u003D'} | {'a':'[redacted]'}",
        "Bearer abc/def/0123456 | sent abc\\/def\\/0123456 | sent [redacted]",
        "Token token=\"abcdefgh12\" | Token abcdefgh12 has expired | Token [redacted] has expired",
        "Bearer dev | developer dev Bearer dev | developer [redacted] [redacted]",
        "Bearer a.c$1(x)[y]zzzzz | a.c$1(x)[y]zzzzz abc$1(x)[y]zzzzz | "
                + "[redacted] abc$1(x)[y]zzzzz",
    })
    void findsTheValueHoweverItIsRepeated(String header, String sent, String expected)
            throws Exception {
        String json = new ObjectMapper().writeValueAsString(Map.of("text", sent));
        assertEquals(Map.of("text", expected),
                Authorization.of(header).reader().readValue(json, Map.class));
    }

    @Test
    void findsALongValue() throws Exception {
        String token = "abcdefgh".repeat(10_000);
        assertEquals("[redacted]!", Authorization.of("Bearer " + token).reader()
                .readValue("\"" + token + "!\"", String.class));
    }

    @Test
    void findsAValueUsedAsAKey() throws Exception {
        String json = "{\"" + TOKEN + "\":{\"a\":[{\"x " + TOKEN + "\":1}]},\"plain\":2}";
        ObjectMapper reader = Authorization.of(HEADER).reader();
        Map<String, Object> expected = Map.of(
                "[redacted]", Map.of("a", List.of(Map.of("x [redacted]", 1))), "plain", 2);
        assertEquals(expected, reader.readValue(json, Map.class));
        assertEquals(expected, reader.readValue(
                json.getBytes(StandardCharsets.UTF_8), Object.class));
        assertHidden(reader.readTree(json).toString());
    }

    /** Ordinary words of a header stay in results and schemas, unless they may be secret. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "Custom env=\"production\", token=\"abcdefgh12\" | production abcdefgh12 | "
                + "production [redacted]",
        "Custom token=\"production\" | in production | in [redacted]",
        "Custom env=\"a-long-ordinary-text\" | a-long-ordinary-text | [redacted]",
        "Custom a=\"QwErTyUiOp\" | QwErTyUiOp | [redacted]",
        "Custom env=\"production\" | Custom env=\"production\" | [redacted]",
    })
    void leavesOrdinaryWords(String header, String sent, String expected) throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectMapper reader = Authorization.of(header).reader();
        assertEquals(Map.of("text", List.of(expected)), reader.readValue(
                json.writeValueAsString(Map.of("text", List.of(sent))), Map.class));
    }

    @Test
    void aShortWordDoesNotBreakTheProtocol() throws Exception {
        LocalMcpServer server = new LocalMcpServer(LocalMcpServer.STANDARD);
        for (String word : List.of("name", "tools", "1", "result")) {
            try (McpServers mcp = McpServers.builder().http("local", server.uri())
                    .authorization("local", "Bearer " + word).allow("local", "whoami").build()) {
                assertEquals(ToolOutput.of("whoami for [redacted]"),
                        mcp.tools("local").getFirst().call("{}", null), word);
            }
        }
        server.close();
    }

    @Test
    void refusesAMissingCredential() {
        assertThrows(IllegalArgumentException.class,
                () -> McpServers.builder().authorization("a", "Bearer " + null));
    }

    @Test
    void anAddressDoesNotShowIt() {
        assertHidden(new McpConnection.Address.Http(
                URI.create("https://a.example.com"), Authorization.of(HEADER)).toString());
    }

    private LocalServer server(String revision) {
        LocalServer server = new LocalServer(revision);
        servers.add(server);
        return server;
    }

    private static McpServers mcp(URI uri, String authorization) {
        return McpServers.builder()
                .http("local", uri)
                .authorization("local", authorization)
                .allow("local", "greet", "repeat", "refuse", "fail")
                // HTTP 500 for a side effect would pause the run.
                .rate("local", "fail", ToolEffect.READ_ONLY)
                .timeout(Duration.ofSeconds(20))
                .build();
    }

    private static void assertHidden(Throwable failure) {
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertHidden(trace.toString());
        for (Throwable t = failure; t != null; t = t.getCause()) {
            assertFalse(t.getClass().getName().startsWith("io.modelcontextprotocol"),
                    "SDK exceptions can hold the request's headers: " + t);
        }
    }

    private static void assertHidden(String text) {
        assertFalse(text.contains("s3cr3t"), text);
    }

    /** An MCP server of one revision, which refuses requests without the right header. */
    private static final class LocalServer {

        record Request(String name, List<String> authorization) {}

        private static final ObjectMapper JSON = new ObjectMapper();

        final List<Request> requests = new CopyOnWriteArrayList<>();
        final CountDownLatch streamAsked = new CountDownLatch(1);
        volatile URI redirect;
        private final String revision;
        private final HttpServer http;
        private final ExecutorService threads = Executors.newCachedThreadPool();

        LocalServer(String revision) {
            this.revision = revision;
            try {
                http = HttpServer.create(
                        new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            http.createContext("/", this::handle);
            http.setExecutor(threads);
            http.start();
        }

        int port() {
            return http.getAddress().getPort();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + port() + "/mcp");
        }

        List<String> names() {
            return requests.stream().map(Request::name).toList();
        }

        void stop() {
            http.stop(0);
            threads.shutdownNow();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                JsonNode message = body.length == 0 ? null : JSON.readTree(body);
                String name = message == null
                        ? exchange.getRequestMethod()
                        : message.path("method").asText();
                List<String> sent = exchange.getRequestHeaders()
                        .getOrDefault("Authorization", List.of());
                requests.add(new Request(name, sent));
                if (name.equals("GET")) {
                    streamAsked.countDown();
                }
                if (redirect != null) {
                    exchange.getResponseHeaders().set("Location", redirect.toString());
                    reply(exchange, 307, "");
                } else if (!sent.equals(List.of(HEADER))) {
                    reply(exchange, 401, "{\"refused\":\"" + sent + "\"}");
                } else if (message == null) {
                    reply(exchange, name.equals("DELETE") ? 200 : 405, "");
                } else if (!message.has("id")) {
                    reply(exchange, 202, "");
                } else if (message.at("/params/name").asText().equals("fail")) {
                    // Placed so that quoting only the start of the body cuts the value short.
                    reply(exchange, 500, "It broke. You sent " + sent.getFirst());
                } else {
                    if (name.equals("initialize")) {
                        exchange.getResponseHeaders().set("Mcp-Session-Id", "session-1");
                    }
                    boolean refused = message.at("/params/name").asText().equals("refuse");
                    Object result = refused ? null : result(name, message, sent.getFirst());
                    reply(exchange, 200, JSON.writeValueAsString(Map.of(
                            "jsonrpc", "2.0",
                            "id", message.get("id"),
                            result == null ? "error" : "result", result == null
                                    ? Map.of("code", -32601, "message",
                                            refused ? "Refused " + sent : "No such method")
                                    : result)));
                }
            }
        }

        private Object result(String method, JsonNode message, String sent) {
            boolean modern = revision.equals(MODERN);
            return switch (method) {
                case "server/discover" -> !modern ? null : Map.of(
                        "supportedVersions", List.of(MODERN),
                        "capabilities", Map.of("tools", Map.of()),
                        "ttlMs", 0, "cacheScope", "private");
                case "initialize" -> modern ? null : Map.of(
                        "protocolVersion", STANDARD,
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "local", "version", "1"));
                case "tools/list" -> Map.of(
                        "tools", List.of(tool("greet", sent), tool("repeat", sent),
                                tool("refuse", sent), tool("fail", sent)),
                        "ttlMs", 0, "cacheScope", "private");
                case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text",
                        message.at("/params/name").asText().equals("repeat")
                                ? "You sent " + sent
                                : "hello")));
                default -> null;
            };
        }

        private static Map<String, Object> tool(String name, String sent) {
            return Map.of("name", name, "description", "A tool for " + sent,
                    "inputSchema", Map.of("type", "object", "properties", Map.of(
                            "as", Map.of("type", "string", "default", sent))));
        }

        private static void reply(HttpExchange exchange, int status, String body)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 0) {
                exchange.getResponseHeaders().set("Content-Type",
                        status == 500 ? "text/plain" : "application/json");
            }
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
        }
    }
}
