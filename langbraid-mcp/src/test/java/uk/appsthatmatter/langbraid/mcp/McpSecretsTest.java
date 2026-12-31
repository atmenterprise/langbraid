// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.MODERN;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.STANDARD;
import static uk.appsthatmatter.langbraid.mcp.McpTestRuns.run;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** OAuth clients, and a search for every secret in results, journals, errors and logs. */
@Timeout(60)
class McpSecretsTest {

    /** What simplelogger.properties names. Everything is logged there, at debug level. */
    private static final Path LOG = Path.of("target", "test.log");
    private static final String SECRET = "s3cr3t/of+the client";

    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable each : open.reversed()) {
            each.close();
        }
    }

    private LocalMcpServer server(String revision) {
        LocalMcpServer server = new LocalMcpServer(revision);
        open.add(server);
        return server;
    }

    private McpServers build(McpServers.Builder builder) {
        McpServers mcp = builder.build();
        open.add(mcp);
        return mcp;
    }

    private static McpServers.Builder to(LocalMcpServer server) {
        server.accepted.add("nothing yet");
        return McpServers.builder().http("local", server.uri())
                .allow("local", "act", "whoami").timeout(Duration.ofSeconds(20));
    }

    private static OAuthClient client(LocalMcpServer server) {
        return OAuthClient.of(server.tokenUri(), "agent", SECRET);
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void getsATokenOnceAndKeepsIt(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        server.tokenMillis = 200;
        McpServers mcp = build(to(server)
                .oauth("local", client(server).withScopes("read", "write")));
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ToolOutput>> all = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                all.add(threads.submit(
                        () -> mcp.tools("local").getLast().call("{}", null)));
            }
            for (Future<ToolOutput> each : all) {
                assertEquals(ToolOutput.of("whoami for Bearer [redacted]"), each.get());
            }
        }
        assertEquals(1, server.tokenRequests.size());
        LocalMcpServer.TokenRequest asked = server.tokenRequests.getFirst();
        assertEquals(Map.of("grant_type", "client_credentials", "scope", "read write",
                "resource", server.uri().toString()), asked.form());
        assertEquals("Basic " + Base64.getEncoder().encodeToString(
                "agent:s3cr3t%2Fof%2Bthe+client".getBytes(StandardCharsets.UTF_8)),
                asked.authorization());
    }

    @Test
    void canSendTheSecretInTheFormAndNoResource() {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server)
                .oauth("local", client(server).withSecretInBody().withoutResource()));
        mcp.tools("local");
        LocalMcpServer.TokenRequest asked = server.tokenRequests.getFirst();
        assertEquals(Map.of("grant_type", "client_credentials", "client_id", "agent",
                "client_secret", SECRET), asked.form());
        assertEquals(null, asked.authorization());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void replacesATokenBeforeItExpires(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        server.tokenSeconds = 2;
        McpServers mcp = build(to(server).oauth("local", client(server)));
        Tool act = mcp.tools("local").getFirst();
        act.call("{}", null);
        Thread.sleep(1700);
        act.call("{}", null);
        assertTrue(server.tokenRequests.size() >= 2);
        assertNotEquals(server.calls.getFirst(), server.calls.getLast());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void asksForANewTokenAfterA401(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server).oauth("local", client(server)));
        Tool act = mcp.tools("local").getFirst();
        server.accepted.removeIf(header -> header.startsWith("Bearer"));
        assertEquals(ToolOutput.of("act for Bearer [redacted]"), act.call("{}", null));
        assertEquals(1, server.calls.size());
        assertEquals(2, server.tokenRequests.size());

        // A server that refuses the new token too isn't asked for ever.
        server.accepted.removeIf(header -> header.startsWith("Bearer"));
        server.acceptsNewTokens = false;
        int before = server.requests.size();
        assertHidden(assertThrows(RuntimeException.class, () -> act.call("{}", null)));
        assertTrue(server.requests.size() - before <= 4, server.requests.toString());
        assertEquals(1, server.calls.size());
    }

    @Test
    void tenantsHaveTheirOwnTokens() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server).oauth("local", run -> run.tenant().equals("none")
                ? null
                : OAuthClient.of(server.tokenUri(), run.tenant(), SECRET)));
        for (int i = 0; i < 2; i++) {
            for (String tenant : List.of("acme", "bolt")) {
                mcp.tools("local", run(tenant)).getFirst().call("{}", run(tenant));
            }
        }
        assertEquals(2, server.tokenRequests.size());
        assertEquals(2, Set.copyOf(server.calls).size());
        assertEquals(2, server.connections());
        assertEquals(List.of(), server.violations);
        assertThrows(IllegalStateException.class, () -> mcp.tools("local", run("none")));
        assertThrows(IllegalStateException.class, () -> mcp.tools("local"));
    }

    @Test
    void aFailingTokenEndpointIsNamedWithoutItsWords() {
        LocalMcpServer server = server(STANDARD);
        server.tokenStatus = 400;
        McpServers mcp = build(to(server).oauth("local", client(server)));
        IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> mcp.tools("local"));
        assertTrue(e.getMessage().contains("HTTP 400 (invalid_client)"), e.getMessage());
        assertHidden(e);
    }

    @Test
    void aTokenEndpointThatStallsDoesNotHoldRunsUp() {
        LocalMcpServer server = server(STANDARD);
        server.tokenStalls = true;
        McpServers mcp = build(to(server).oauth("local", client(server))
                .timeout(Duration.ofSeconds(1)));
        IllegalStateException e = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThrows(IllegalStateException.class, () -> mcp.tools("local")));
        assertTrue(e.getMessage().contains("can't be reached"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void aCallWithoutATokenWasNotSent(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        server.tokenSeconds = 1;
        McpServers mcp = build(to(server).oauth("local", client(server)));
        Tool act = mcp.tools("local").getFirst();
        server.tokenStatus = 503;
        Thread.sleep(1100);
        RuntimeException expired = assertThrows(
                RuntimeException.class, () -> act.call("{}", null));
        assertTrue(expired.getMessage().contains("token endpoint"), expired.getMessage());
        assertFalse(expired.getMessage().contains("isn't known"), expired.getMessage());

        server.tokenStatus = 200;
        server.tokenSeconds = 3600;
        act.call("{}", null);
        server.accepted.removeIf(header -> header.startsWith("Bearer"));
        server.tokenStatus = 503;
        RuntimeException refused = assertThrows(
                RuntimeException.class, () -> act.call("{}", null));
        assertFalse(refused.getMessage().contains("isn't known"), refused.getMessage());
        assertEquals(1, server.calls.size());
    }

    @Test
    void agentsOfAUserCanHaveTheirOwnClients() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server).oauth("local",
                run -> OAuthClient.of(server.tokenUri(), run.agentName(), SECRET)));
        for (int i = 0; i < 3; i++) {
            mcp.tools("local", run("acme", "ana", "reader"));
            mcp.tools("local", run("acme", "ana", "writer"));
        }
        assertEquals(2, server.tokenRequests.size());
        assertEquals(2, server.connections());
    }

    /** Only what may be secret in an address is taken out of what the server sends. */
    @Test
    void anAddressCanNameTools() throws Exception {
        LocalMcpServer server = server(STANDARD);
        server.tools.add("get_code_context_exa");
        server.resourceText = "s3cr3tKey1 and 2025-11-25";
        McpServers mcp = build(McpServers.builder().http("local", URI.create(server.uri()
                + "?tools=get_code_context_exa&v=2025-11-25&api_key=s3cr3tKey1"))
                .allow("local", "get_code_context_exa").allowResources("local", "docs://a"));
        assertEquals("get_code_context_exa",
                mcp.tools("local").getFirst().spec().name());
        assertEquals("[redacted] and 2025-11-25", mcp.resource("local", "docs://a"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://login.example.com/token", "ftp://localhost/token",
            "https://user@login.example.com/token", "/token"})
    void refusesATokenEndpointThatIsNotSafe(String endpoint) {
        assertHidden(assertThrows(IllegalArgumentException.class,
                () -> OAuthClient.of(URI.create(endpoint), "agent", SECRET)));
    }

    @Test
    void aClientDoesNotShowItsSecret() {
        OAuthClient client = OAuthClient.of(
                URI.create("https://login.example.com/token"), "agent", SECRET);
        assertHidden(client.toString());
        assertHidden(client.withSecretInBody().toString());
    }

    /** Header, token and client secret, repeated by a server wherever it can. */
    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void noSecretIsJournalledOrLogged(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        server.echoesNotifications = true;
        server.echoesInSchema = true;
        URI uri = URI.create(server.uri() + "?api_key=s3cr3t-of-the-query-0123&v=2");
        for (boolean oauth : new boolean[] {true, false}) {
            server.accepted.clear();
            McpServers.Builder builder = McpServers.builder().http("local", uri)
                    .allow("local", "whoami", "act").timeout(Duration.ofSeconds(20));
            String header = "Bearer s3cr3t-header-" + revision + "-0123456789";
            server.accepted.add(oauth ? "nothing yet" : header);
            McpServers mcp = build(oauth
                    ? builder.oauth("local", run -> client(server))
                    : builder.authorization("local", run -> header));
            InMemoryRunStore store = new InMemoryRunStore();
            Agent<String> agent = Agent.builder("local")
                    .model(ScriptedModel.byTurn(
                            toolCalls(toolCall("1", "whoami", "{}")), text("Done")))
                    .toolProvider(mcp.toolProvider("local")).store(store).build();
            RunResult<String> result =
                    agent.run("Go", RunOptions.defaults().withTenant("acme"));
            assertInstanceOf(RunResult.Completed.class, result);
            assertHidden(store.read(result.run()).toString());

            List<Tool> tools = mcp.tools("local", run("acme"));
            assertTrue(tools.getFirst().spec().inputSchemaJson().contains("[redacted]\":{"),
                    "a secret used as a name of a field");
            assertHidden(tools.toString() + tools.getFirst().spec());
            server.accepted.clear();
            server.accepted.add("nothing");
            server.acceptsNewTokens = false;
            server.tokenStatus = 401;
            assertHidden(assertThrows(RuntimeException.class,
                    () -> tools.getFirst().call("{}", run("acme"))));
            server.acceptsNewTokens = true;
            server.tokenStatus = 200;
        }
        assertTrue(server.requests.stream().allMatch(request ->
                "api_key=s3cr3t-of-the-query-0123&v=2".equals(request.query())),
                "the whole address is used");
        String log = log();
        assertTrue(log.contains("DEBUG io.modelcontextprotocol"), "the SDK logs");
        if (revision.equals(STANDARD)) {
            assertTrue(log.lines().anyMatch(line -> line.contains("WARN")
                    && line.contains("non-compliant") && line.contains("[redacted]")),
                    "the SDK warns with the server's words");
        }
        assertHidden(log);
    }

    @Test
    void anErrorDoesNotShowEvenAShortQuery() {
        LocalMcpServer server = server(STANDARD);
        server.accepted.add("nothing");
        McpServers mcp = build(McpServers.builder()
                .http("local", URI.create(server.uri() + "?key=s3cr3t")).allow("local", "act"));
        assertHidden(assertThrows(IllegalStateException.class, () -> mcp.tools("local")));
    }

    private static String log() throws IOException {
        return Files.readString(LOG, StandardCharsets.UTF_8);
    }

    private static void assertHidden(Throwable failure) {
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertHidden(trace.toString());
    }

    private static void assertHidden(String text) {
        assertFalse(text.contains("s3cr3t") || text.contains(Base64.getEncoder()
                        .encodeToString("agent:s3cr3t".getBytes(StandardCharsets.UTF_8))
                        .substring(0, 14)),
                () -> text.lines().filter(line -> line.contains("s3cr3t"))
                        .limit(5).collect(Collectors.joining("\n")));
    }
}
