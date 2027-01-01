// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/**
 * Runs that went wrong in different ways. Each writes its run record to
 * {@code target/run-records}, where {@code spec/tests/test_run_records.py} finds the cause of
 * each from the record alone.
 */
@Timeout(10)
class RunRecordCasesTest {

    record Order(String id) {}

    record Review(String draft, int score) {}

    private static final Path OUT = Path.of("target", "run-records");
    private static final ScriptedReply SEND = toolCalls(toolCall("1", "send", "{\"id\":\"7\"}"));

    private final RunStore store = new InMemoryRunStore();

    @BeforeAll
    static void clean() throws IOException {
        Files.createDirectories(OUT);
        try (var files = Files.list(OUT)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
    }

    @Test
    void rejectedTool() {
        Agent<String> agent = agent(send(), ScriptedModel.byTurn(SEND, text("Not sent")))
                .requireApproval("send").build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Send order 7"));
        RunResult<String> done = agent.resume(waiting.run(),
                List.of(waiting.pending().getFirst().reject("user-17", "wrong customer")));
        write("rejected-tool", agent.runRecord(done.run()));
    }

    @Test
    void reachedLimit() {
        Agent<String> agent = agent(lookup(), ScriptedModel.of(
                toolCalls(toolCall("1", "lookup", "{\"id\":\"7\"}")),
                toolCalls(toolCall("2", "lookup", "{\"id\":\"8\"}")),
                text("never")))
                .limits(Limits.defaults().withMaxModelCalls(2)).build();
        write("reached-limit", agent.runRecord(agent.run("Look up orders").run()));
    }

    @Test
    void reachedContextLimit() {
        Tool verbose = Tools.of("lookup", "Look up an order", Order.class, ToolEffect.READ_ONLY,
                (order, context) -> "x".repeat(30_000));
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("1", "lookup", "{\"id\":\"7\"}"))
                        .withUsage(new Usage(130, 5)), text("never"));
        Agent<String> agent = Agent.builder("orders").model(model).tools(verbose).store(store)
                .contentStore(new InMemoryContentStore())
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(250)).build();
        write("context-limit", agent.runRecord(agent.run("Look up order 7").run()));
    }

    @Test
    void summarisedConversation() {
        Tool verbose = Tools.of("lookup", "Look up an order", Order.class, ToolEffect.READ_ONLY,
                (order, context) -> "Order " + order.id() + " was shipped. " + "x".repeat(4200));
        ScriptedModel model = ScriptedModel.of(
                toolCalls(toolCall("1", "lookup", "{\"id\":\"7\"}")),
                toolCalls(toolCall("2", "lookup", "{\"id\":\"8\"}")),
                text("Order 7 was shipped."),
                text("Orders 7 and 8 were shipped."));
        Agent<String> agent = Agent.builder("orders").model(model).tools(verbose).store(store)
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(2400))
                .compactor(Compactor.summarising()).build();
        RunResult<String> result = agent.run("Where are orders 7 and 8?");
        assertInstanceOf(RunResult.Completed.class, result);
        write("summarised-conversation", agent.runRecord(result.run()));
    }

    @Test
    void loadedSkill() {
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("1", "load_skill", "{\"name\":\"shipping\"}")),
                toolCalls(toolCall("2", "send", "{\"id\":\"7\"}")),
                text("Order 7 is on its way."));
        Skills skills = Skills.of(Skill.of("shipping", "Use to send orders", "Send it once.")
                .withTools(send()));
        for (boolean additions : List.of(true, false)) {
            Agent<String> agent = Agent.builder("orders").store(store).skills(skills)
                    .model(additions ? model : model.withCapabilities(
                            ModelInfo.Capability.TOOLS)).build();
            RunResult<String> result = agent.run("Send order 7");
            assertInstanceOf(RunResult.Completed.class, result);
            write(additions ? "loaded-skill" : "loaded-skill-in-a-new-segment",
                    agent.runRecord(result.run()));
        }
    }

    @Test
    void chosenTools() {
        ScriptedReply lookup = toolCalls(toolCall("2", "lookup", "{\"id\":\"7\"}"));
        Tool lookupTool = Tools.of("lookup", "Look up an order", Order.class,
                ToolEffect.READ_ONLY, (order, context) -> "Order " + order.id() + " is packed");
        Agent<String> searching = Agent.builder("orders").store(store)
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "search_tools", "{\"query\":\"look up order\"}")),
                        lookup, text("Order 7 is packed.")))
                .tools(lookupTool, send()).toolSelector(ToolSelector.search(1)).build();
        write("found-tools", searching.runRecord(searching.run("Where is order 7?").run()));
        Agent<String> choosing = Agent.builder("orders").store(store)
                .model(ScriptedModel.byTurn(lookup, text("Order 7 is packed.")))
                .tools(lookupTool, send()).toolSelector(selection ->
                        selection.messages().size() == 1 ? List.of("lookup") : List.of()).build();
        write("chosen-tools", choosing.runRecord(choosing.run("Where is order 7?").run()));
    }

    @Test
    void failedTool() {
        Tool broken = Tools.of("send", "Send an order", Order.class, ToolEffect.SIDE_EFFECT,
                (order, context) -> {
                    throw new IllegalStateException("mail server refused the connection");
                });
        Agent<String> agent = agent(broken, ScriptedModel.of(SEND, text("It failed"))).build();
        write("failed-tool", agent.runRecord(agent.run("Send order 7").run()));
    }

    @Test
    void interruptedTool() throws InterruptedException {
        Cancellation cancellation = new Cancellation();
        CountDownLatch release = new CountDownLatch(1);
        Tool slow = Tools.of("send", "Send an order", Order.class, ToolEffect.SIDE_EFFECT,
                (order, context) -> {
                    cancellation.cancel();
                    // Ignores the interrupt, as some tools do.
                    while (release.getCount() > 0) {
                        Thread.onSpinWait();
                    }
                    return "sent";
                });
        Agent<String> agent = agent(slow, ScriptedModel.of(SEND, text("Sent"))).build();
        RunResult<String> result = agent.run("Send order 7",
                RunOptions.defaults().withCancellation(cancellation));
        write("interrupted-tool", agent.runRecord(result.run()));
        release.countDown();
    }

    @Test
    void toolRunningWhenTheProcessDied() {
        KillingStore dying = new KillingStore(store);
        Agent<String> before = agent(send(), ScriptedModel.byTurn(SEND, text("Sent")))
                .store(dying).build();
        assertThrows(Killed.class, () -> before.run("Send order 7"));

        Agent<String> after = agent(send(), ScriptedModel.byTurn(SEND, text("Sent"))).build();
        RunResult<String> waiting = after.resume(dying.run);
        assertInstanceOf(RunResult.AwaitingDecision.class, waiting);
        write("outcome-unknown", after.runRecord(waiting.run()));
        String timeline = RunTimeline.render(after.runRecord(waiting.run()));
        assertTrue(timeline.contains("the run stopped while this ran, so its outcome is unknown"),
                timeline);
    }

    @Test
    void fallback() {
        ScriptedModel first = ScriptedModel.of(
                (request, onDelta) -> {
                    throw new ModelException("529 overloaded", true, null);
                })
                .withName("example", "first-model");
        ScriptedModel backup = ScriptedModel.of(text("Done")).withName("example", "backup-model");
        Agent<String> agent = Agent.builder("writer")
                .model(FallbackModel.of(first, backup))
                .retryPolicy(new RetryPolicy(1, Duration.ZERO))
                .store(store)
                .build();
        write("fallback", agent.runRecord(agent.run("Write").run()));
    }

    @Test
    void unexpectedRoute() {
        // The route reads the score, which the check step set from the wrong field.
        Graph<Review> graph = Graph.builder("review", Review.class)
                .step("draft", ToolEffect.READ_ONLY, review -> new Review("A rough draft", 0))
                .step("check", ToolEffect.READ_ONLY,
                        review -> new Review(review.draft(), review.draft().length()))
                .step("publish", ToolEffect.SIDE_EFFECT, review -> review)
                .start("draft")
                .edge("draft", "check")
                .route("check", review -> review.score() >= 10 ? "publish" : "draft",
                        "publish", "draft")
                .edge("publish", Graph.END)
                .maxSteps(10)
                .store(store)
                .build();
        RunResult<Review> result = graph.run(new Review("", 0));
        assertInstanceOf(RunResult.Completed.class, result);
        RunRecord record = graph.runRecord(result.run());
        write("unexpected-route", record);
        String timeline = RunTimeline.render(record);
        assertTrue(timeline.contains("routed     to publish from the output, of publish, draft"),
                timeline);
        RunGraph.Node check = RunGraph.of(record).nodes().get(1);
        assertEquals("publish", check.next());
        assertEquals(List.of("publish", "draft"), check.routeTargets());
        assertTrue(RunGraph.of(record).toMermaid().contains("routed to publish"));
    }

    private AgentBuilderWithStore agent(Tool tool, ScriptedModel model) {
        return new AgentBuilderWithStore(Agent.builder("orders").model(model).tools(tool)
                .store(store));
    }

    /** Lets each case finish configuring the agent. */
    private record AgentBuilderWithStore(AgentBuilder<String> builder) {

        AgentBuilderWithStore requireApproval(String tool) {
            builder.requireApproval(tool);
            return this;
        }

        AgentBuilderWithStore limits(Limits limits) {
            builder.limits(limits);
            return this;
        }

        AgentBuilderWithStore store(RunStore value) {
            builder.store(value);
            return this;
        }

        Agent<String> build() {
            return builder.build();
        }
    }

    private static Tool send() {
        return Tools.of("send", "Send an order", Order.class, ToolEffect.SIDE_EFFECT,
                (order, context) -> "sent");
    }

    private static Tool lookup() {
        return Tools.of("lookup", "Look up an order", Order.class, ToolEffect.READ_ONLY,
                (order, context) -> "found");
    }

    private static void write(String name, RunRecord record) {
        JsonNode json = Spec.check("run-record", record.toJson());
        try {
            Files.writeString(OUT.resolve(name + ".json"), json.toPrettyString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Thrown where the process died. */
    static final class Killed extends Error {

        private static final long serialVersionUID = 1L;
    }

    /** Dies after saving that a tool started, before its result is saved. */
    static final class KillingStore implements RunStore {

        private final RunStore inner;
        private boolean dead;
        RunId run;

        KillingStore(RunStore inner) {
            this.inner = inner;
        }

        @Override
        public synchronized void append(
                RunId id, long expectedSequence, List<JournalEntry> entries) {
            if (run == null) {
                run = id;
            }
            if (dead || entries.getFirst().type().equals("tool_finished")) {
                // A process that has died writes nothing more.
                dead = true;
                throw new Killed();
            }
            inner.append(id, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId id) {
            return inner.read(id);
        }

        @Override
        public boolean exists(RunId id) {
            return inner.exists(id);
        }

        @Override
        public List<JournalEntry> readFromLast(RunId id, String type) {
            return inner.readFromLast(id, type);
        }

        @Override
        public synchronized void delete(RunId id) {
            if (dead) {
                throw new Killed();
            }
            inner.delete(id);
        }
    }
}
