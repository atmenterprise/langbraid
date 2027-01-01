// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * The M3 exit scenario: {@code clients/python/tests/scenario.py} starts a graph, streams it,
 * drops the connection, reconnects, approves a step and reads the run record, while another
 * user tries to read and approve the run. It also holds a conversation, which a second process
 * continues and deletes after the server has restarted.
 *
 * <p>Skipped without {@code python3}, unless {@code LANGBRAID_PYTHON=required}, as in CI.
 */
class PythonClientTest {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();

    @Test
    void aPythonProgramFollowsAndApprovesARunWithoutRepeatingIt() throws Exception {
        boolean required = "required".equals(System.getenv("LANGBRAID_PYTHON"));
        assumeTrue(required || python(), "python3 is not installed");
        InMemoryRunStore store = new InMemoryRunStore();
        Orders orders = new Orders(store, 500);
        AtomicInteger refunds = new AtomicInteger();
        Agent<String> support = support(store, refunds);

        String printed = scenario(orders, support, store);

        String run = printed.lines().reduce((first, last) -> last).orElseThrow();
        assertEquals(1, orders.started(), "the run started once");
        assertEquals(1, orders.sent.get(), "the approved step ran once");
        assertTrue(orders.graph.runRecord(new RunId(run)).toJson()
                .contains("\"decidedBy\":\"alice\""));

        // Another process, and another server, carry on with the conversation.
        scenario(orders, support, store, "continue");
        assertEquals(1, refunds.get(), "the approved call ran once");
    }

    /** Runs the scenario against a server of its own, and returns what it printed. */
    private static String scenario(
            Orders orders, Agent<String> support, RunStore store, String... arguments)
            throws Exception {
        try (LangbraidServer server = LangbraidServer.builder()
                .graph(orders.graph)
                .agent(support)
                .authenticator(Authenticator.tokens(Map.of("a-token", "alice", "b-token", "bob")))
                .store(store)
                .bind("127.0.0.1", 0)
                .start()) {
            List<String> command = new ArrayList<>(List.of("python3", "tests/scenario.py"));
            command.addAll(List.of(arguments));
            ProcessBuilder python = new ProcessBuilder(command)
                    .directory(ROOT.resolve("clients/python").toFile())
                    .redirectErrorStream(true);
            python.environment().putAll(Map.of(
                    "LANGBRAID_URL", server.uri().toString(),
                    "ALICE_TOKEN", "a-token",
                    "BOB_TOKEN", "b-token",
                    "PYTHONPATH", ROOT.resolve("clients/python").toString()));
            Path output = Files.createTempFile("scenario", ".txt");
            Process process = python.redirectOutput(output.toFile()).start();
            boolean ended = process.waitFor(60, TimeUnit.SECONDS);
            if (!ended) {
                process.destroyForcibly();
            }
            String printed = Files.readString(output, StandardCharsets.UTF_8).trim();
            Files.delete(output);

            assertTrue(ended, "the scenario timed out: " + printed);
            assertEquals(0, process.exitValue(), printed);
            return printed;
        }
    }

    record Refund(String order) {}

    /** Answers the first message of a conversation, and refunds an order for the second. */
    private static Agent<String> support(RunStore store, AtomicInteger refunds) {
        return Agent.builder("support")
                .model(ScriptedModel.byTurn(
                        ScriptedReply.text("30 days."),
                        ScriptedReply.toolCalls(ScriptedReply.toolCall(
                                "1", "refund", "{\"order\":\"7\"}")),
                        ScriptedReply.text("Done.")))
                .tools(Tools.of("refund", "Refunds an order", Refund.class,
                        ToolEffect.SIDE_EFFECT, (refund, context) -> {
                            refunds.incrementAndGet();
                            return "refunded";
                        }))
                .requireApproval("refund").store(store).build();
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
