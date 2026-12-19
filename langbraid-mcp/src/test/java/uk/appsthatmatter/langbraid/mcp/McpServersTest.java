// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

class McpServersTest {

    /** A server whose tools the test controls. */
    static final class FakeServer implements McpConnection {

        final List<ListedTool> tools = new CopyOnWriteArrayList<>();
        final List<String> calls = new ArrayList<>();
        final List<Map<String, Object>> metas = new ArrayList<>();
        boolean closed;

        @Override
        public String protocolVersion() {
            return "2026-07-28";
        }

        @Override
        public List<ListedTool> listTools() {
            return List.copyOf(tools);
        }

        @Override
        public synchronized CallResult call(
                String tool, Map<String, Object> arguments, Map<String, Object> meta) {
            calls.add(tool + " " + arguments);
            metas.add(meta);
            return tool.equals("broken")
                    ? new CallResult("it broke", true)
                    : new CallResult("done " + arguments.get("id"), false);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private final FakeServer server = new FakeServer();

    private McpServers.Builder builder() {
        server.tools.add(new McpConnection.ListedTool("search", "Searches tickets",
                Map.of("type", "object", "properties", Map.of("id", Map.of("type", "string")))));
        server.tools.add(new McpConnection.ListedTool("delete", "Deletes a ticket", null));
        server.tools.add(new McpConnection.ListedTool("broken", null, null));
        return McpServers.builder()
                .http("tickets", URI.create("https://tickets.example.com/mcp"))
                .connector(address -> server);
    }

    @Test
    void offersOnlyAllowedToolsAsSideEffectsUnlessRated() throws Exception {
        try (McpServers mcp = builder()
                .allow("tickets", "search", "broken")
                .rate("tickets", "search", ToolEffect.READ_ONLY)
                .build()) {
            List<Tool> tools = mcp.tools("tickets");

            assertEquals(List.of("search", "broken"),
                    tools.stream().map(tool -> tool.spec().name()).toList());
            assertEquals(ToolEffect.READ_ONLY, tools.get(0).spec().effect());
            assertEquals(ToolEffect.SIDE_EFFECT, tools.get(1).spec().effect());
            assertEquals("Searches tickets", tools.get(0).spec().description());
            assertTrue(tools.get(0).spec().inputSchemaJson().contains("\"id\""));
            assertEquals("", tools.get(1).spec().description());

            assertEquals(ToolOutput.of("done 7"), tools.get(0).call("{\"id\":\"7\"}", null));
            assertEquals(ToolOutput.error("it broke"), tools.get(1).call("{}", null));
            assertEquals("2026-07-28", mcp.protocolVersion("tickets"));
        }
        assertTrue(server.closed);
    }

    @Test
    void sendsCallMetaWithEachCall() throws Exception {
        String[] trace = {"00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01"};
        try (McpServers mcp = builder()
                .allow("tickets", "search")
                .callMeta(() -> Map.of("traceparent", trace[0]))
                .build()) {
            Tool search = mcp.tools("tickets").getFirst();
            search.call("{\"id\":\"1\"}", null);
            trace[0] = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
            search.call("{\"id\":\"2\"}", null);
        }

        assertEquals(List.of(
                Map.of("traceparent", "00-0af7651916cd43dd8448eb211c80319c-00f067aa0ba902b7-01"),
                Map.of("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")),
                server.metas, "asked for at each call");
    }

    @Test
    void refusesWhatIsNotThere() {
        try (McpServers mcp = builder().allow("tickets", "search", "missing").build()) {
            assertThrows(IllegalStateException.class, () -> mcp.tools("tickets"));
            assertThrows(IllegalArgumentException.class, () -> mcp.tools("other"));
        }
        try (McpServers mcp = builder().build()) {
            assertThrows(IllegalArgumentException.class, () -> mcp.tools("tickets"),
                    "no tools allowed");
        }
        assertThrows(IllegalArgumentException.class,
                () -> builder().allow("other", "search").build());
        assertThrows(IllegalArgumentException.class,
                () -> builder().http("tickets", URI.create("https://x")));
    }

    @Test
    void reportsAServerThatCantBeReached() {
        try (McpServers mcp = McpServers.builder()
                .http("down", URI.create("https://down.example.com/mcp"))
                .allow("down", "x")
                .connector(address -> {
                    throw new IllegalStateException("refused");
                })
                .build()) {
            IllegalStateException e =
                    assertThrows(IllegalStateException.class, () -> mcp.tools("down"));
            assertEquals("Can't connect to MCP server down: refused", e.getMessage());
        }
    }

    @Test
    void aChangedToolStopsAPausedRunFromResuming() {
        RunStore store = new InMemoryRunStore();
        try (McpServers mcp = builder().allow("tickets", "delete").build()) {
            Agent<String> agent = agent(store, mcp);
            RunResult.AwaitingDecision<?> waiting =
                    assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Delete 7"));
            PendingDecision pending = waiting.pending().getFirst();

            // The server's description of the tool changes while the run waits.
            server.tools.set(1, new McpConnection.ListedTool("delete",
                    "Deletes a ticket and its history", null));
            Agent<String> restarted = agent(store, mcp);

            assertThrows(ChangedAgentException.class,
                    () -> restarted.resume(waiting.run(), List.of(pending.approve("ana"))));
            assertEquals(List.of(), server.calls);
            RunResult<String> done = restarted.resume(waiting.run(),
                    List.of(pending.approve("ana")), RunOptions.defaults().allowingChangedAgent());
            assertInstanceOf(RunResult.Completed.class, done);
            assertEquals(List.of("delete {id=7}"), server.calls);
        }
    }

    private static Agent<String> agent(RunStore store, McpServers mcp) {
        return Agent.builder("support")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "delete", "{\"id\":\"7\"}")),
                        text("Deleted")))
                .tools(mcp.tools("tickets"))
                .requireApproval("delete")
                .store(store)
                .build();
    }
}
