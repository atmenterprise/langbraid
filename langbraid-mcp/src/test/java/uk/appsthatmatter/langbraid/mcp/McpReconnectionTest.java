// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.MODERN;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.STANDARD;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** Loses sessions, connections and answers of local servers. */
@Timeout(60)
class McpReconnectionTest {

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
        return McpServers.builder().http("local", server.uri())
                .allow("local", "act", "whoami")
                .rate("local", "whoami", ToolEffect.READ_ONLY)
                .timeout(Duration.ofSeconds(20));
    }

    @Test
    void opensANewSessionWhenTheServerForgotTheOldOne() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server));
        Tool act = mcp.tools("local").getFirst();
        server.sessions.clear();
        assertEquals(ToolOutput.of("act for null"), act.call("{}", null));
        assertEquals(1, server.calls.size(), "the refused request never took effect");
        assertEquals(ToolOutput.of("act for null"), act.call("{}", null));
        assertEquals(1, mcp.openConnections());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void connectsAgainWhenTheServerIsBack(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server));
        Tool whoami = mcp.tools("local").getLast();
        mcp.check("local");
        server.stop();
        assertThrows(IllegalStateException.class, () -> mcp.check("local"));
        assertThrows(IllegalStateException.class, () -> whoami.call("{}", null));
        server.start();
        mcp.check("local");
        assertEquals(ToolOutput.of("whoami for null"), whoami.call("{}", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void neverRepeatsASideEffectWhoseAnswerWasLost(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server));
        InMemoryRunStore store = new InMemoryRunStore();
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("1", "act", "{}")), text("Done"));
        Agent<String> agent = Agent.builder("local")
                .model(model)
                .toolProvider(mcp.toolProvider("local"))
                .store(store)
                .build();
        mcp.check("local");
        server.drops.set(1);
        RunResult<String> result = agent.run("Go");
        PendingDecision pending =
                ((RunResult.AwaitingDecision<String>) result).pending().getFirst();
        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending.reason());
        assertEquals("act", pending.toolName());
        assertEquals(1, server.calls.size());
        assertEquals(1, model.requests().size(), "the model isn't told anything yet");
        assertInstanceOf(RunResult.Completed.class, agent.resume(
                result.run(), List.of(pending.reject("ann", "it was done"))));
        assertEquals(1, server.calls.size());

        // The next call is sent, on a connection that works.
        assertEquals(ToolOutput.of("act for null"),
                mcp.tools("local").getFirst().call("{}", null));
        assertEquals(2, server.calls.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void repeatsAReadOnlyCallOnce(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server));
        Tool whoami = mcp.tools("local").getLast();
        server.drops.set(1);
        assertEquals(ToolOutput.of("whoami for null"), whoami.call("{}", null));
        assertEquals(2, server.calls.size());

        server.drops.set(5);
        assertThrows(RuntimeException.class, () -> whoami.call("{}", null));
        assertEquals(4, server.calls.size(), "only once more");
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void doesNotRepeatACallThatTimedOut(String revision) {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server).timeout(Duration.ofSeconds(2)));
        List<Tool> tools = mcp.tools("local");
        server.callMillis = 4000;
        assertThrows(RuntimeException.class, () -> tools.getLast().call("{}", null));
        OutcomeUnknownException e = assertThrows(OutcomeUnknownException.class,
                () -> tools.getFirst().call("{}", null));
        assertTrue(e.getMessage().contains("isn't known whether"), e.getMessage());
        assertEquals(2, server.calls.size());
    }

    @Test
    void checksAConnectionThatWasUnused() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server).checkAfter(Duration.ZERO));
        Tool act = mcp.tools("local").getFirst();
        act.call("{}", null);
        assertTrue(server.count("ping") > 0);
        server.sessions.clear();
        act.call("{}", null);
        assertEquals(2, server.calls.size());
        assertEquals(2, server.connections());
    }

    @Test
    void newRunsSeeNewToolsAndOldOnesKeepTheirs() {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server));
        List<Tool> before = mcp.tools("local");
        server.description = "Another tool";
        assertEquals("A tool", before.getFirst().spec().description());
        assertEquals("Another tool", mcp.tools("local").getFirst().spec().description());
        server.tools.remove("act");
        IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> mcp.tools("local"));
        assertTrue(e.getMessage().contains("has no tool named act"), e.getMessage());
    }

    @Test
    void failsClearlyOnceClosed() {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(to(server));
        Tool act = mcp.tools("local").getFirst();
        mcp.close();
        assertThrows(IllegalStateException.class, () -> act.call("{}", null));
        assertTrue(server.sessions.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({MODERN + ",429", STANDARD + ",429", MODERN + ",400", STANDARD + ",400"})
    void aRefusedCallIsNotCalledUnknown(String revision, int status) {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server));
        List<Tool> tools = mcp.tools("local");
        server.refusal = status;
        for (Tool tool : tools) {
            RuntimeException e = assertThrows(
                    RuntimeException.class, () -> tool.call("{}", null));
            assertFalse(e.getMessage().contains("isn't known"), e.getMessage());
            assertFalse(e instanceof OutcomeUnknownException, e.toString());
            assertTrue(e.getMessage().contains(String.valueOf(status)), e.getMessage());
            assertTrue(e.getMessage().contains("No"), "what the server said: " + e.getMessage());
        }
        assertEquals(List.of(), server.calls);
        if (status == 429) {
            assertEquals(2, server.count("tools/call"), "none is repeated");
        }
    }

    /** The server, or a gateway in front of it, may have failed after the tool ran. */
    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void aServersFailureLeavesASideEffectUnknown(String revision) {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server).authorization("local", "Bearer s3cr3t-0123456789"));
        Tool act = mcp.tools("local").getFirst();
        server.refusal = 502;
        OutcomeUnknownException e = assertThrows(
                OutcomeUnknownException.class, () -> act.call("{}", null));
        assertFalse(e.toString().contains("s3cr3t"), e.toString());
        assertEquals(1, server.count("tools/call"));
    }

    /** Only HTTP 404 for a request with a session means that the server forgot the session. */
    @ParameterizedTest
    @CsvSource({
        MODERN + ",400,1,false", MODERN + ",404,1,false",
        STANDARD + ",400,1,false", STANDARD + ",404,2,true"})
    void onlyALostSessionLetsASideEffectBeSentAgain(
            String revision, int status, int sent, boolean works) throws Exception {
        for (boolean header : new boolean[] {false, true}) {
            LocalMcpServer server = server(revision);
            McpServers.Builder builder = to(server);
            McpServers mcp = build(header
                    ? builder.authorization("local", "Bearer s3cr3t-0123456789")
                    : builder);
            Tool act = mcp.tools("local").getFirst();
            server.refusal = status;
            server.refusals.set(1);
            if (works) {
                act.call("{}", null);
            } else {
                RuntimeException e = assertThrows(
                        RuntimeException.class, () -> act.call("{}", null));
                assertTrue(e.getMessage().contains(String.valueOf(status)), e.getMessage());
                if (revision.equals(STANDARD)) {
                    assertEquals("MCP server local refused the call to act: HTTP 400 from "
                            + server.uri() + ": {\"error\":\"No\"}", e.getMessage());
                }
            }
            assertEquals(sent, server.count("tools/call"));
            assertEquals(works ? 1 : 0, server.calls.size());

            // The next call works, on the same session if the server still knows it.
            act.call("{}", null);
            assertEquals(works ? 2 : 1, server.calls.size());
            assertEquals(works ? 2 : 1, server.sessionsOpened(), "sessions");
        }
    }

    /** Some servers say HTTP 400 instead of 404. Then the next call has a new session. */
    @Test
    void recoversIfHttp400MeantAnUnknownSession() throws Exception {
        LocalMcpServer server = server(STANDARD);
        server.unknownSession = 400;
        McpServers mcp = build(to(server));
        List<Tool> tools = mcp.tools("local");
        server.sessions.clear();
        RuntimeException e = assertThrows(
                RuntimeException.class, () -> tools.getFirst().call("{}", null));
        assertTrue(e.getMessage().contains("HTTP 400"), e.getMessage());
        assertEquals(0, server.calls.size());
        tools.getFirst().call("{}", null);
        assertEquals(1, server.calls.size());

        server.sessions.clear();
        tools.getLast().call("{}", null);
        assertEquals(2, server.calls.size(), "a tool that only reads is called again at once");
    }

    @Test
    void aToolThatIsGoneIsNotCalled() {
        LocalMcpServer server = server(MODERN);
        McpServers mcp = build(to(server));
        Tool act = mcp.tools("local").getFirst();
        server.tools.remove("act");
        IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> act.call("{}", null));
        assertEquals("The server no longer has a tool named act", e.getMessage());
        assertEquals(0, server.count("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void sendsAnIdempotencyKeyThatStaysTheSame(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(to(server).rate("local", "whoami", ToolEffect.IDEMPOTENT)
                .callMeta(() -> Map.of("example.com/a", "b")));
        List<Tool> tools = mcp.tools("local");
        server.drops.set(1);
        tools.getLast().call("{}", McpTestRuns.run("acme"));
        tools.getFirst().call("{}", McpTestRuns.run("acme"));
        List<String> keys = server.metas.stream().map(meta -> meta.path(
                "uk.appsthatmatter.langbraid/idempotency-key").asText()).toList();
        assertEquals(List.of("call", "call", ""), keys);
        server.metas.forEach(meta -> assertEquals("b", meta.path("example.com/a").asText()));
    }

    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void anEmptyCursorEndsAList(String revision) {
        LocalMcpServer server = server(revision);
        server.endsListsWithAnEmptyCursor = true;
        McpServers mcp = build(to(server).allowPrompts("local", "review"));
        assertEquals(3, mcp.tools("local").size());
        assertEquals(1, server.count("prompts/list"));
    }

    /** As when a server's process has ended, which the SDK doesn't notice at once. */
    @Test
    void givesUpAConnectionThatDoesNotAnswerACheck() {
        AtomicInteger opened = new AtomicInteger();
        McpServers mcp = build(McpServers.builder().stdio("local", "x")
                .timeout(Duration.ofSeconds(1)).checkAfter(Duration.ZERO)
                .connector(address -> new SilentConnection(opened.incrementAndGet() == 1)));
        assertEquals("1", mcp.protocolVersion("local"));
        assertEquals("1", mcp.protocolVersion("local"));
        assertEquals(2, opened.get());
    }

    private record SilentConnection(boolean silent) implements McpConnection {

        @Override
        public String protocolVersion() {
            return "1";
        }

        @Override
        public void ping() {
            if (silent) {
                LockSupport.park();
            }
        }

        @Override
        public List<ListedTool> listTools() {
            return List.of();
        }

        @Override
        public CallResult call(
                String tool, Map<String, Object> arguments, Map<String, Object> meta) {
            return new CallResult("", false);
        }

        @Override
        public void close() {}
    }
}
