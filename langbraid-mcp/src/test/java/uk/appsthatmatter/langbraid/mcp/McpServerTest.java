// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/** Uses the MCP SDK's own clients as hosts, and plain HTTP for what they would never send. */
class McpServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "uk.appsthatmatter.langbraid/idempotency-key";
    private static final Map<String, Object> REFUND = Map.of("input", "Refund order o-7");
    private static final Authenticator USERS =
            Authenticator.tokens(Map.of("alice-token", "alice", "bob-token", "bob"));

    private final Set<RunId> journals = ConcurrentHashMap.newKeySet();
    private volatile boolean failReads;
    private final RunStore kept = new InMemoryRunStore();
    private final RunStore store = new RunStore() {
        @Override
        public void append(RunId run, long expectedSize, List<JournalEntry> entries) {
            kept.append(run, expectedSize, entries);
            journals.add(run);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            if (failReads) {
                throw new IllegalStateException("the store is down");
            }
            return kept.read(run);
        }
    };
    private final ServedAgents.Refunds refunds = new ServedAgents.Refunds();
    private final ServedAgents agents = new ServedAgents(store, refunds);
    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        agents.release.countDown();
        for (AutoCloseable closeable : open.reversed()) {
            closeable.close();
        }
    }

    @Test
    void aHostStartsAnAgentApprovesACallAndResumesItOnANewServer() {
        McpServer first = start(agents.offered().acceptDecisions());
        McpSchema.CallToolResult paused = call(host(first, "alice-token"), "support", REFUND);

        assertEquals("awaiting_decision", status(paused), text(paused));
        assertFalse(paused.isError());
        String run = runId(paused);
        JsonNode pending = structured(paused).at("/pending/0");
        assertEquals("refund", pending.path("tool").asText());
        assertEquals("{\"order\":\"o-7\"}", pending.path("arguments").toString());
        assertEquals("approval_required", pending.path("reason").asText());
        assertTrue(text(paused).contains(run) && text(paused).contains("refund"), text(paused));
        assertEquals(List.of(), refunds);
        first.close();

        ServedAgents restarted = new ServedAgents(store, refunds);
        McpServer second = start(restarted.offered().acceptDecisions());
        McpSchema.CallToolResult done = call(host(second, "alice-token"), "continue_run",
                Map.of("runId", run, "decisions", List.of(Map.of(
                        "callId", pending.path("callId").asText(), "outcome", "approve",
                        "decidedBy", "mallory"))));

        assertEquals("completed", status(done), text(done));
        assertEquals("Refunded o-7", text(done));
        assertEquals("Refunded o-7", structured(done).path("output").asText());
        assertEquals(List.of("o-7 for alice"), refunds);
        String record = restarted.support.runRecord(new RunId(run)).toJson();
        assertTrue(record.contains("\"decidedBy\":\"alice\""), record);
        assertFalse(record.contains("mallory"), record);
    }

    @Test
    void aHostOfTheNewestRevisionDoesTheSame() {
        McpServer server = start(agents.offered().acceptDecisions());
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder(server.uri())
                .requestCustomizer(McpHttpRequestCustomizer.fromSync((request, headers, context) ->
                        headers.set("Authorization", "Bearer alice-token")))
                .build();
        var client = io.modelcontextprotocol.modern.client.McpClient.sync(transport)
                .clientInfo(new io.modelcontextprotocol.modern.McpSchema.Implementation(
                        "host", null, "1", null, null, null))
                .build();
        var tools = client.listTools().list().tools().stream()
                .collect(Collectors.toMap(tool -> tool.name(), tool -> tool));
        assertFalse(tools.get("support").annotations().readOnlyHint());

        var paused = client.tool(tools.get("support")).arguments(REFUND).call();
        JsonNode run = JSON.valueToTree(paused.structuredContent());
        assertEquals("awaiting_decision", run.path("status").asText());
        var done = client.tool(tools.get("continue_run")).arguments(Map.of(
                "runId", run.path("runId").asText(), "decisions", List.of(Map.of(
                        "callId", run.at("/pending/0/callId").asText(),
                        "outcome", "approve")))).call();

        assertEquals("completed",
                JSON.valueToTree(done.structuredContent()).path("status").asText());
        assertEquals(List.of("o-7 for alice"), refunds);
        var wrong = client.tool(tools.get("support")).arguments(Map.of("question", "?")).call();
        assertTrue(wrong.isError());
    }

    @Test
    void ourOwnClientStartsOneRunForACallSentTwice() {
        McpServer server = start(agents.offered());
        try (McpServers mcp = McpServers.builder().http("agents", server.uri())
                .authorization("agents", "Bearer alice-token")
                .allow("agents", "greeter")
                .rate("agents", "greeter", ToolEffect.IDEMPOTENT)
                .build()) {
            var tool = mcp.tools("agents").getFirst();
            var context = McpTestRuns.run(null);
            for (int i = 0; i < 2; i++) {
                assertEquals("Hello", invoke(() -> tool.call("{\"input\":\"Hi\"}", context)
                        .toString().contains("Hello") ? "Hello" : "?"));
            }
        }
        assertEquals(1, runsOf("alice"));
    }

    @Test
    void describesItsToolsHonestlyAndOffersOnlyWhatAUserMayStart() {
        RunAccess access = new RunAccess() {
            @Override
            public boolean canStart(String user, String target) {
                return user.equals("alice") || target.equals("greeter");
            }
        };
        McpServer server = start(agents.offered().access(access));

        Map<String, McpSchema.Tool> tools = tools(host(server, "alice-token"));
        assertEquals(Set.of("support", "greeter", "slow", "broken", "limited", "pricing",
                "continue_run", "cancel_run"), tools.keySet());
        for (McpSchema.Tool tool : tools.values()) {
            assertFalse(tool.annotations().readOnlyHint(), tool.name());
            assertTrue(tool.annotations().destructiveHint(), tool.name());
        }
        assertTrue(tools.get("greeter").description().startsWith("Says hello"));
        assertTrue(JSON.valueToTree(tools.get("pricing").inputSchema())
                .at("/properties/item").isObject());
        assertFalse(tools.get("continue_run").inputSchema().toString().contains("decisions"));

        McpSyncClient bob = host(server, "bob-token");
        assertEquals(Set.of("greeter", "continue_run", "cancel_run"), tools(bob).keySet());
        String hidden = assertThrows(RuntimeException.class,
                () -> call(bob, "support", REFUND)).getMessage();
        String missing = assertThrows(RuntimeException.class,
                () -> call(bob, "nothing", REFUND)).getMessage();
        assertEquals(missing, hidden);
    }

    @Test
    void runsAGraphAndReturnsItsState() {
        McpSyncClient host = host(start(agents.offered()), "alice-token");

        McpSchema.CallToolResult done = call(host, "pricing", Map.of("item", "tea", "price", 0));

        assertEquals("{\"item\":\"tea\",\"price\":5}",
                structured(done).path("output").toString());
        assertTrue(call(host, "pricing", Map.of("item", 3)).isError());
    }

    @Test
    void doesNotTakeDecisionsUnlessItIsTold() {
        McpServer server = start(agents.offered());
        McpSyncClient alice = host(server, "alice-token");
        McpSchema.CallToolResult paused = call(alice, "support", REFUND);

        McpSchema.CallToolResult refused = decide(alice, paused, "approve");

        assertTrue(refused.isError());
        assertEquals("awaiting_decision", status(call(alice, "continue_run",
                Map.of("runId", runId(paused)))));
        assertEquals(List.of(), refunds);
        // Someone decides in the application, and the host sees the result.
        agents.support.resume(new RunId(runId(paused)), List.of(
                new uk.appsthatmatter.langbraid.core.approval.PendingDecision(
                        structured(paused).at("/pending/0/callId").asText(), "refund", "{}",
                        uk.appsthatmatter.langbraid.core.approval.PendingDecision.Reason
                                .APPROVAL_REQUIRED).approve("carol")));
        assertEquals("Refunded o-7",
                text(call(alice, "continue_run", Map.of("runId", runId(paused)))));
    }

    @Test
    void runAccessRestrictsWhoDecides() {
        RunAccess fourEyes = new RunAccess() {
            @Override
            public boolean canRead(String user, RunInfo run) {
                return true;
            }

            @Override
            public boolean canDecide(String user, RunInfo run) {
                return !run.owner().equals(user);
            }
        };
        McpServer server = start(agents.offered().acceptDecisions().access(fourEyes));
        McpSyncClient alice = host(server, "alice-token");
        McpSchema.CallToolResult paused = call(alice, "support", REFUND);
        assertTrue(text(paused).contains("can't be decided here"), text(paused));

        assertTrue(decide(alice, paused, "approve").isError());
        assertEquals(List.of(), refunds);
        assertEquals("completed", status(decide(host(server, "bob-token"), paused, "approve")));
        assertEquals(List.of("o-7 for alice"), refunds, "the run still works for its owner");
        assertTrue(agents.support.runRecord(new RunId(runId(paused))).toJson()
                .contains("\"decidedBy\":\"bob\""));
    }

    @Test
    void anotherUsersRunLooksLikeNone() {
        McpServer server = start(agents.offered().acceptDecisions());
        McpSchema.CallToolResult paused = call(host(server, "alice-token"), "support", REFUND);
        McpSyncClient bob = host(server, "bob-token");
        String unknown = RunId.random().value();

        for (String tool : List.of("continue_run", "cancel_run")) {
            McpSchema.CallToolResult foreign =
                    call(bob, tool, Map.of("runId", runId(paused)));
            assertTrue(foreign.isError());
            assertNull(foreign.structuredContent());
            assertEquals(text(call(bob, tool, Map.of("runId", unknown))), text(foreign));
        }
        assertEquals(text(call(bob, "continue_run", Map.of("runId", unknown, "resume", true))),
                text(decide(bob, paused, "approve")));
        assertEquals(List.of(), refunds);
        assertEquals("awaiting_decision", status(call(host(server, "alice-token"),
                "continue_run", Map.of("runId", runId(paused)))));
    }

    @Test
    void theSameUserNameInAnotherTenantIsSomeoneElse() {
        Authenticator tenants = Authenticator.bearerCallers(token -> new Caller("alice", token));
        McpServer server = open(agents.offered().acceptDecisions()
                .authenticator(tenants).start());
        McpSyncClient acme = host(server, "acme");
        McpSyncClient globex = host(server, "globex");
        McpSchema.CallToolResult paused = call(acme, "support", REFUND);
        Map<String, Object> run = Map.of("runId", runId(paused));
        String missing = text(call(globex, "continue_run", Map.of("runId", "no-such-run")));

        assertEquals(missing, text(call(globex, "continue_run", run)));
        assertEquals(missing, text(call(globex, "cancel_run", run)));
        assertEquals(missing, text(decide(globex, paused, "approve")));
        assertEquals(List.of(), refunds);

        assertEquals("completed", status(decide(acme, paused, "approve")));
        assertEquals(List.of("o-7 for alice"), refunds);
        String record = agents.support.runRecord(new RunId(runId(paused))).toJson();
        assertTrue(record.contains("\"tenant\":\"acme\""), record);
    }

    @Test
    void aSessionIdIsNoAuthentication() throws Exception {
        McpServer server = start(agents.offered());
        HttpResponse<String> opened = post(server, "alice-token", initialize());
        assertEquals(200, opened.statusCode(), opened.body());
        assertTrue(opened.headers().firstValue("Mcp-Session-Id").isEmpty(),
                "there are no sessions to steal");
        McpSchema.CallToolResult paused = call(host(server, "alice-token"), "support", REFUND);

        String read = message("tools/call", "{\"name\":\"continue_run\",\"arguments\":"
                + "{\"runId\":\"" + runId(paused) + "\"}}");
        assertEquals(401, post(server, null, read, "Mcp-Session-Id", "alices").statusCode());
        HttpResponse<String> bobs =
                post(server, "bob-token", read, "Mcp-Session-Id", "alices");
        assertTrue(bobs.body().contains("There is no such run"), bobs.body());
    }

    @Test
    void everyRequestNeedsCredentials() throws Exception {
        McpServer server = start(agents.offered());

        for (String body : List.of(initialize(), message("tools/list", "{}"),
                message("ping", "{}"), "not json",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")) {
            assertEquals(401, post(server, null, body).statusCode(), body);
            HttpResponse<String> wrong = post(server, "mallory-token", body);
            assertEquals(401, wrong.statusCode(), body);
            assertFalse(wrong.body().contains("mallory"), wrong.body());
            assertEquals("Bearer", wrong.headers().firstValue("WWW-Authenticate").orElse(null));
        }
        assertEquals(405, send(request(server, "alice-token").GET()).statusCode());
        assertEquals(405, send(request(server, "alice-token").DELETE()).statusCode());
        assertEquals(401, send(request(server, null).GET()).statusCode());
        assertThrows(IllegalStateException.class, () -> agents.offered().bind("0.0.0.0", 0)
                .start());
        assertThrows(IllegalStateException.class,
                () -> agents.offered().allowedHosts("mcp.example.com").start());
    }

    @Test
    void refusesOtherOriginsAndHostNames() throws Exception {
        McpServer local = open(new ServedAgents(store, refunds).offered().start());
        String list = message("tools/list", "{}");

        assertEquals(200, post(local, null, list).statusCode());
        assertEquals(403, post(local, null, list, "Origin", "http://evil.example")
                .statusCode());
        assertEquals(403, post(local, null, list, "Origin", "null").statusCode());
        assertEquals(421, raw(local, "evil.example:" + local.uri().getPort(), list));
        assertEquals(421, raw(local, "localhost.evil.example", list));
        assertEquals(421, raw(local, "localhost@evil.example", list));
        assertEquals(200, raw(local, "LOCALHOST:" + local.uri().getPort(), list));

        McpServer behindProxy = start(agents.offered().allowedHosts("mcp.example.com")
                .allowedOrigins("https://app.example.com"));
        assertEquals(421, post(behindProxy, "alice-token", list).statusCode());
        assertEquals(401, raw(behindProxy, "mcp.example.com", list));
        McpServer inCompose = start(agents.offered().allowedHosts("mcp_server"));
        assertEquals(401, raw(inCompose, "mcp_server:8081", list));

        McpServer six = open(agents.offered().bind("::1", 0).start());
        assertEquals(200, post(six, null, list).statusCode());
        assertEquals(403, post(start(agents.offered()), "alice-token", list,
                "Origin", "https://app.example.com").statusCode());
    }

    @Test
    void aWebPageOfAnAllowedOriginCanCall() throws Exception {
        String origin = "https://app.example.com";
        McpServer server = start(agents.offered().allowedOrigins(origin));

        HttpResponse<String> asked = send(request(server, null).header("Origin", origin)
                .header("Access-Control-Request-Headers", "authorization,content-type")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertEquals(204, asked.statusCode());
        assertEquals(origin, asked.headers().firstValue("Access-Control-Allow-Origin").get());
        assertEquals("authorization,content-type",
                asked.headers().firstValue("Access-Control-Allow-Headers").get());
        HttpResponse<String> answer = post(server, "alice-token",
                message("tools/list", "{}"), "Origin", origin);
        assertEquals(200, answer.statusCode());
        assertEquals(origin, answer.headers().firstValue("Access-Control-Allow-Origin").get());

        HttpResponse<String> other = send(request(server, null)
                .header("Origin", "https://evil.example")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertEquals(403, other.statusCode());
        assertTrue(other.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void aStoreThatFailsAfterTheStartDoesNotInviteASecondRun() {
        McpServer server = start(agents.offered());
        McpSyncClient alice = host(server, "alice-token");
        failReads = true;
        McpSchema.CallToolResult failed = call(alice, "greeter", Map.of("input", "Hi"));
        failReads = false;

        assertTrue(failed.isError());
        assertTrue(text(failed).contains("again"), text(failed));
        assertFalse(text(failed).contains("store is down"), text(failed));
    }

    @Test
    void manyWaitingCallsLeaveRoomForTheRun() throws Exception {
        McpServer server = start(agents.offered());
        String start = message("tools/call", "{\"name\":\"slow\",\"arguments\":"
                + "{\"input\":\"Go\"},\"_meta\":{\"" + KEY + "\":\"k1\"}}");
        List<Future<HttpResponse<String>>> waiting = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
                HttpClient http = HttpClient.newHttpClient()) {
            for (int i = 0; i < 300; i++) {
                waiting.add(threads.submit(() -> http.send(request(server, "alice-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(start)).build(),
                        HttpResponse.BodyHandlers.ofString())));
            }
            Thread.sleep(1000);
            long released = System.nanoTime();
            agents.release.countDown();
            for (Future<HttpResponse<String>> call : waiting) {
                assertTrue(call.get().body().contains("Finally"), call.get().body());
            }
            assertTrue(System.nanoTime() - released < Duration.ofSeconds(30).toNanos());
        }
        assertEquals(1, runsOf("alice"));
    }

    @Test
    void refusesWhatIsNotAnMcpRequestWithoutSayingMore() throws Exception {
        McpServer server = start(agents.offered());

        String big = message("tools/call", "{\"name\":\"greeter\",\"arguments\":{\"input\":\""
                + "x".repeat(1 << 20) + "\"}}");
        assertEquals(413, post(server, "alice-token", big).statusCode());
        assertEquals(415, send(request(server, "alice-token").header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(initialize()))).statusCode());
        assertEquals(400, post(server, "alice-token", "{").statusCode());
        assertEquals(400, post(server, "alice-token", "[" + initialize() + "]").statusCode());
        assertEquals(400, post(server, "alice-token", message("tools/list", "{}"),
                "MCP-Protocol-Version", "1999-01-01").statusCode());
        assertEquals(202, post(server, "alice-token", "{\"jsonrpc\":\"2.0\",\"method\":"
                + "\"notifications/cancelled\",\"params\":{\"requestId\":1}}").statusCode());
        for (String params : List.of("{\"name\":3}", "[]", "null",
                "{\"name\":\"greeter\",\"arguments\":[1]}",
                "{\"name\":\"greeter\",\"arguments\":{\"input\":3}}",
                "{\"name\":\"continue_run\",\"arguments\":{\"runId\":{}}}")) {
            String answer = post(server, "alice-token", message("tools/call", params)).body();
            assertTrue(answer.contains("error") || answer.contains("\"isError\":true"), answer);
            assertFalse(answer.contains("Exception") || answer.contains("java.")
                    || answer.contains("jackson"), answer);
        }
        assertEquals(0, runsOf("alice"));
        // The newest revision repeats parts of the body in headers, which must agree.
        String modern = message("tools/list", "{\"_meta\":{"
                + "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}");
        assertEquals(400, post(server, "alice-token", modern).statusCode());
        assertEquals(400, post(server, "alice-token", modern, "Mcp-Method", "tools/call",
                "MCP-Protocol-Version", "2026-07-28").statusCode());
        assertEquals(200, post(server, "alice-token", modern, "Mcp-Method", "tools/list",
                "MCP-Protocol-Version", "2026-07-28").statusCode());
    }

    @Test
    void theSameKeyFromTheSameUserIsTheSameRun() throws Exception {
        McpServer server = start(agents.offered());
        McpSyncClient alice = host(server, "alice-token");
        McpSchema.CallToolRequest request = McpSchema.CallToolRequest.builder("support")
                .arguments(REFUND).meta(Map.of(KEY, "k1")).build();

        List<McpSchema.CallToolResult> answers = together(
                () -> alice.callTool(request),
                () -> host(server, "alice-token").callTool(request));
        assertEquals(runId(answers.get(0)), runId(answers.get(1)));
        assertEquals(1, agents.model.requests().size());

        ServedAgents restarted = new ServedAgents(store, refunds);
        McpSyncClient later = host(start(restarted.offered()), "alice-token");
        assertEquals(runId(answers.get(0)), runId(later.callTool(request)));
        assertEquals(0, restarted.model.requests().size());
        assertNotEquals(runId(answers.get(0)),
                runId(host(server, "bob-token").callTool(request)), "keys belong to a user");
        McpSchema.CallToolResult changed = alice.callTool(McpSchema.CallToolRequest
                .builder("support").arguments(Map.of("input", "Something else"))
                .meta(Map.of(KEY, "k1")).build());
        assertTrue(changed.isError());
        assertTrue(alice.callTool(McpSchema.CallToolRequest.builder("greeter").arguments(REFUND)
                .meta(Map.of(KEY, "k".repeat(256))).build()).isError());
    }

    @Test
    void ofTwoDecisionsMadeTogetherOneCounts() throws Exception {
        McpServer server = start(agents.offered().acceptDecisions());
        McpSchema.CallToolResult paused = call(host(server, "alice-token"), "support", REFUND);
        McpSyncClient one = host(server, "alice-token");
        McpSyncClient two = host(server, "alice-token");

        List<McpSchema.CallToolResult> answers = together(
                () -> decide(one, paused, "approve"), () -> decide(two, paused, "approve"));

        assertEquals(1, answers.stream().filter(answer -> !answer.isError()).count());
        McpSchema.CallToolResult refused =
                answers.stream().filter(McpSchema.CallToolResult::isError).findFirst().get();
        assertTrue(text(refused).contains("continue_run"), text(refused));
        assertEquals(List.of("o-7 for alice"), refunds);
        assertEquals("Refunded o-7",
                text(call(one, "continue_run", Map.of("runId", runId(paused)))));
    }

    @Test
    void decisionsThatAreNotAListAreAnError() {
        McpSyncClient alice = host(start(agents.offered().acceptDecisions()), "alice-token");
        String run = runId(call(alice, "support", REFUND));

        McpSchema.CallToolResult refused = call(alice, "continue_run", Map.of("runId", run,
                "decisions", "[{\"callId\":\"c1\",\"outcome\":\"approve\"}]"));

        assertTrue(refused.isError());
        assertEquals("decisions is a list", text(refused));
    }

    @Test
    void aRejectionNeedsNoReason() {
        McpSyncClient alice = host(start(agents.offered().acceptDecisions()), "alice-token");

        McpSchema.CallToolResult done =
                decide(alice, call(alice, "support", REFUND), "reject");

        assertEquals("completed", status(done), text(done));
        assertEquals(List.of(), refunds);
    }

    @Test
    void aLongRunOutlivesTheCallThatStartedIt() throws Exception {
        McpServer server = start(agents.offered().maxWait(Duration.ofMillis(200)));
        McpSyncClient alice = host(server, "alice-token");

        McpSchema.CallToolResult running = call(alice, "slow", Map.of("input", "Go"));
        assertEquals("running", status(running));
        assertFalse(running.isError());
        assertEquals("running", status(call(alice, "continue_run",
                Map.of("runId", runId(running), "resume", false))));
        assertTrue(call(alice, "continue_run", Map.of("runId", runId(running), "resume", true))
                .isError(), "it isn't interrupted");
        agents.release.countDown();
        McpTestRuns.eventually("the run completes", () -> text(call(alice, "continue_run",
                Map.of("runId", runId(running)))).equals("Finally"));
    }

    @Test
    void aHostThatGoesAwayDoesNotStopItsRun() throws Exception {
        McpServer server = start(agents.offered());
        String start = message("tools/call",
                "{\"name\":\"slow\",\"arguments\":{\"input\":\"Go\"},\"_meta\":{\"" + KEY
                        + "\":\"k1\"}}");
        assertThrows(IOException.class, () -> send(request(server, "alice-token")
                .timeout(Duration.ofMillis(500))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(start))));

        agents.release.countDown();
        HttpResponse<String> again = post(server, "alice-token", start);

        assertTrue(again.body().contains("Finally"), again.body());
        assertEquals(1, runsOf("alice"));
    }

    @Test
    void goesOnWithARunThatAnotherServerLeft() throws Exception {
        McpServer first = start(agents.offered().maxWait(Duration.ofMillis(100)));
        String run = runId(call(host(first, "alice-token"), "slow", Map.of("input", "Go")));
        first.close();

        ServedAgents restarted = new ServedAgents(store, refunds);
        restarted.release.countDown();
        McpSyncClient alice = host(start(restarted.offered()), "alice-token");
        McpSchema.CallToolResult interrupted =
                call(alice, "continue_run", Map.of("runId", run));
        assertEquals("interrupted", status(interrupted), text(interrupted));
        assertEquals("Finally", text(call(alice, "continue_run",
                Map.of("runId", run, "resume", true))));
    }

    @Test
    void failedLimitedAndCancelledRunsAreErrors() throws Exception {
        McpServer server = start(agents.offered().maxWait(Duration.ofMillis(300)));
        McpSyncClient alice = host(server, "alice-token");

        McpSchema.CallToolResult failed = call(alice, "broken", Map.of("input", "Go"));
        assertTrue(failed.isError());
        assertEquals("failed", status(failed));
        assertFalse(failed.toString().contains("hunter2"), failed.toString());
        McpSchema.CallToolResult limited = call(alice, "limited", Map.of("input", "Go"));
        assertTrue(limited.isError());
        assertEquals("limit_reached", status(limited), text(limited));
        assertTrue(text(limited).contains("model calls"), text(limited));

        String slow = runId(call(alice, "slow", Map.of("input", "Go")));
        assertFalse(call(alice, "cancel_run", Map.of("runId", slow)).isError());
        agents.release.countDown();
        McpTestRuns.eventually("the run stops", () -> {
            McpSchema.CallToolResult seen = call(alice, "continue_run", Map.of("runId", slow));
            return seen.isError() && status(seen).equals("cancelled");
        });
        assertTrue(call(alice, "cancel_run", Map.of("runId", slow)).isError());
    }

    @Test
    void refusesNamesThatCannotBeTools() {
        for (String name : List.of("continue_run", "cancel_run", "two words", "")) {
            Agent<String> agent = Agent.builder(name)
                    .model(ScriptedModel.of(ScriptedReply.text("Hi"))).build();
            assertThrows(IllegalArgumentException.class, () -> McpServer.of(agent), name);
        }
        assertThrows(IllegalArgumentException.class,
                () -> McpServer.of(agents.greeter).agent(agents.greeter));
        assertThrows(IllegalStateException.class, () -> McpServer.builder().start());
    }

    /** Without the server's part, a host that repeats its call would start the run again. */
    @Test
    void aDeletedRunIsGoneAndItsKeyDoesNotStartItAgain() {
        RunStore own = new InMemoryRunStore();
        ServedAgents served = new ServedAgents(own, refunds);
        McpServer server = open(served.offered().authenticator(USERS).store(own).start());
        McpSyncClient alice = host(server, "alice-token");
        McpSchema.CallToolRequest request = McpSchema.CallToolRequest.builder("greeter")
                .arguments(Map.of("input", "Hi")).meta(Map.of(KEY, "k-1")).build();
        String run = runId(alice.callTool(request));
        assertEquals(run, runId(alice.callTool(request)));

        assertEquals(1, server.retention().dryRun().deleteRun(new RunId(run)).runs());
        assertEquals("completed", status(call(alice, "continue_run", Map.of("runId", run))));
        assertEquals(1, server.retention().deleteRun(new RunId(run)).runs());

        assertFalse(own.exists(new RunId(run)));
        assertTrue(call(alice, "continue_run", Map.of("runId", run)).isError());
        McpSchema.CallToolResult again = alice.callTool(request);
        assertTrue(again.isError());
        assertTrue(text(again).contains("deleted"), text(again));
        assertFalse(own.exists(new RunId(run)));
    }

    private McpServer start(McpServer.Builder builder) {
        return open(builder.authenticator(USERS).store(store).start());
    }

    private <T extends AutoCloseable> T open(T closeable) {
        open.add(closeable);
        return closeable;
    }

    private McpSyncClient host(McpServer server, String token) {
        URI uri = server.uri();
        McpSyncClient client = McpClient.sync(HttpClientStreamableHttpTransport
                        .builder(uri.resolve("/").toString())
                        .endpoint(uri.getPath())
                        .addHttpRequestCustomizer((request, method, address, body, context) ->
                                request.setHeader("Authorization", "Bearer " + token))
                        .build())
                .build();
        client.initialize();
        synchronized (open) {
            open.add(client);
        }
        return client;
    }

    private static McpSchema.CallToolResult call(
            McpSyncClient host, String tool, Map<String, Object> arguments) {
        return host.callTool(
                McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
    }

    private static McpSchema.CallToolResult decide(
            McpSyncClient host, McpSchema.CallToolResult paused, String outcome) {
        return call(host, "continue_run", Map.of("runId", runId(paused), "decisions",
                List.of(Map.of("callId", structured(paused).at("/pending/0/callId").asText(),
                        "outcome", outcome))));
    }

    private static Map<String, McpSchema.Tool> tools(McpSyncClient host) {
        return host.listTools().tools().stream()
                .collect(Collectors.toMap(McpSchema.Tool::name, tool -> tool));
    }

    private static JsonNode structured(McpSchema.CallToolResult result) {
        return JSON.valueToTree(result.structuredContent());
    }

    private static String status(McpSchema.CallToolResult result) {
        return structured(result).path("status").asText();
    }

    private static String runId(McpSchema.CallToolResult result) {
        return structured(result).path("runId").asText();
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().getFirst()).text();
    }

    /** How many runs the server accepted from the user, by what it keeps about them. */
    private long runsOf(String user) {
        return journals.stream().filter(run -> run.value().startsWith("langbraid-server/run/"))
                .filter(run -> store.read(run).getFirst().dataJson()
                        .contains("\"owner\":\"" + user + "\""))
                .count();
    }

    private static <T> List<T> together(Callable<T> one, Callable<T> other) throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<T> results = new ArrayList<>();
            for (Future<T> future : threads.invokeAll(List.of(one, other))) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static <T> T invoke(Callable<T> call) {
        try {
            return call.call();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String message(String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":"
                + params + "}";
    }

    private static String initialize() {
        return message("initialize", "{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"host\",\"version\":\"1\"}}");
    }

    private static HttpRequest.Builder request(McpServer server, String token) {
        HttpRequest.Builder request = HttpRequest.newBuilder(server.uri())
                .header("Accept", "application/json, text/event-stream");
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private static HttpResponse<String> post(
            McpServer server, String token, String body, String... headers) throws Exception {
        HttpRequest.Builder request = request(server, token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return send(request);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Sends a request with this Host header, which Java's client doesn't allow. */
    private static int raw(McpServer server, String host, String body) throws IOException {
        try (Socket socket = new Socket(server.uri().getHost(), server.uri().getPort())) {
            socket.getOutputStream().write(("POST /mcp HTTP/1.1\r\nHost: " + host
                    + "\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "
                    + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
            String status = new String(
                    socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(status.split(" ", 3)[1]);
        }
    }
}
