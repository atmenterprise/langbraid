// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.content.FileContentStore;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.retention.KeptReason;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.retention.RetentionDecision;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** What is deleted and what is kept. {@code RunStoreContract} stops a deletion at every write. */
@Timeout(60)
class RetentionTest {

    record Item(String id) {}

    private final InMemoryRunStore store = new InMemoryRunStore(1_000_000);
    private final List<RetentionDecision> decisions = new ArrayList<>();
    private final Retention retention = new Retention(store).withListener(decisions::add);
    private final ConversationId id = ConversationId.random();
    private final RunOptions turn = RunOptions.defaults().withConversation(id);

    @Test
    void deletesOnlyWhatFinishedBeforeTheTime() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("One"))).build();
        RunId old = agent.run("a").run();
        Instant before = afterNow();
        RunId recent = agent.run("b").run();

        assertEquals(new RetentionReport(1, 0, Map.of()),
                retention.dryRun().deleteFinishedBefore(before));
        assertTrue(store.exists(old));
        assertEquals(new RetentionReport(1, 0, Map.of()), retention.deleteFinishedBefore(before));

        assertFalse(store.exists(old));
        assertTrue(store.exists(recent));
        assertEquals(List.of(new RetentionDecision(old, null, 1, null),
                new RetentionDecision(old, null, 1, null)), decisions);
        assertEquals(Map.of(KeptReason.UNKNOWN, 1L), retention.deleteRun(old).kept());
    }

    @Test
    void keepsARunThatACallerStillNeeds() throws Exception {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(text("Helped"))).build();
        Agent<String> agent = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}"),
                        toolCall("2", "save", "{\"id\":\"1\"}")), text("Done")))
                .tools(helper.asTool("Helps"), save()).requireApproval("save").build();
        RunId caller = agent.run("a").run();
        RunId nested = childOf(caller);
        Instant early = afterNow();

        assertEquals(new RetentionReport(0, 0, Map.of(KeptReason.STARTED_BY_RUN, 1L)),
                retention.deleteFinishedBefore(early));
        assertEquals(Map.of(KeptReason.STARTED_BY_RUN, 1L), retention.deleteRun(nested).kept());
        assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L), retention.deleteRun(caller).kept());
        approve(agent, caller);
        assertEquals(Map.of(KeptReason.STARTED_BY_RUN, 1L),
                retention.deleteFinishedBefore(early).kept(), "its caller finished too recently");
        assertTrue(store.exists(nested));
        assertEquals(new RetentionReport(2, 0, Map.of()),
                retention.deleteFinishedBefore(afterNow()));
        assertFalse(store.exists(nested));
        assertFalse(store.exists(caller));
    }

    /** The application deleted only the caller. */
    @Test
    void deletesANestedRunWhoseCallerIsGone() throws Exception {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(text("Helped"))).build();
        RunId caller = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}")), text("Done")))
                .tools(helper.asTool("Helps")).build().run("a").run();
        RunId nested = childOf(caller);
        store.delete(caller);

        assertEquals(1, retention.deleteFinishedBefore(afterNow()).runs());
        assertFalse(store.exists(nested));
    }

    @Test
    void keepsARunWhoseOutcomeIsUnknown() throws Exception {
        Tool unsure = Tools.of("save", "Saves", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    throw new OutcomeUnknownException("no answer", null);
                });
        RunResult<String> result = agent(ScriptedModel.of(
                toolCalls(toolCall("1", "save", "{\"id\":\"1\"}")))).tools(unsure).build().run("a");
        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN,
                ((RunResult.AwaitingDecision<String>) result).pending().getFirst().reason());

        assertEquals(RetentionReport.NONE, retention.deleteFinishedBefore(afterNow()));
        assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L), retention.deleteRun(result.run()).kept());
        assertTrue(store.exists(result.run()));
    }

    @Test
    void deletesAConversationOnlyOnceItsLatestTurnIsOld() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("One"), text("Two"), text("Three")))
                .build();
        RunId first = agent.run("a", turn).run();
        agent.run("b", turn);
        Instant before = afterNow();
        agent.run("c", turn);

        assertEquals(new RetentionReport(0, 0, Map.of(KeptReason.IN_CONVERSATION, 2L)),
                retention.deleteFinishedBefore(before));
        assertEquals(List.of(KeptReason.IN_CONVERSATION),
                List.copyOf(retention.deleteRun(first).kept().keySet()));
        assertEquals(3, new Conversations(store).read(id).orElseThrow().turns().size());

        decisions.clear();
        assertEquals(new RetentionReport(3, 1, Map.of()),
                retention.deleteFinishedBefore(afterNow()));
        assertEquals(List.of(new RetentionDecision(null, id, 3, null)), decisions);
        assertTrue(new Conversations(store).read(id).isEmpty());
        assertEquals(Map.of(KeptReason.UNKNOWN, 1L), retention.deleteConversation(id).kept());
    }

    @Test
    void keepsAConversationWhoseLatestTurnIsPaused() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(
                text("One"), toolCalls(toolCall("1", "save", "{\"id\":\"1\"}")), text("Two")))
                .tools(save()).requireApproval("save").build();
        agent.run("a", turn);
        RunId paused = agent.run("b", turn).run();

        assertEquals(new RetentionReport(0, 0, Map.of(KeptReason.IN_CONVERSATION, 1L)),
                retention.deleteFinishedBefore(afterNow()));
        for (Retention each : List.of(retention, retention.dryRun())) {
            assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L), each.deleteConversation(id).kept());
        }
        approve(agent, paused);
        assertEquals(new RetentionReport(2, 1, Map.of()), retention.deleteConversation(id));
    }

    /** One turn was given up before its run started, and one could still be about to start. */
    @Test
    void aTurnThatNeverStartedHoldsAConversationUpOnlyWhileItIsRecent() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("One"), text("Two"))).build();
        agent.run("a", turn);
        startWithoutRunning();
        agent.run("b", turn);
        Instant before = afterNow();
        startWithoutRunning();

        assertEquals(Map.of(KeptReason.IN_CONVERSATION, 2L),
                retention.deleteFinishedBefore(before).kept());
        RetentionReport report = retention.deleteFinishedBefore(afterNow());

        assertEquals(1, report.conversations());
        assertTrue(new Conversations(store).read(id).isEmpty());
        retention.deleteFinishedBefore(afterNow());
        assertEquals(List.of(), store.listByLastEntry("run_finished", afterNow(), null, 10));
    }

    /** A conversation that goes on needs what keeps the turn from starting after all. */
    @Test
    void aTurnThatWasGivenUpStaysOutWhileItsConversationGoesOn() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("One"), text("Two"))).build();
        startWithoutRunning();
        RunId lost = new Conversations(store).read(id).orElseThrow().turns().getFirst().run();
        agent.run("a", turn);
        Instant before = afterNow();
        agent.run("b", turn);

        assertEquals(new RetentionReport(0, 0, Map.of(KeptReason.IN_CONVERSATION, 1L)),
                retention.deleteFinishedBefore(before));

        assertThrows(ConflictException.class, () -> agent.run("lost", turn.withRunId(lost)));
        assertEquals(new RetentionReport(2, 1, Map.of()),
                retention.deleteFinishedBefore(afterNow()));
        assertFalse(store.exists(lost));
        assertEquals(List.of(), store.listByLastEntry("run_finished", afterNow(), null, 10));
    }

    /** A run that ends doesn't wait for a tool that doesn't stop. */
    @Test
    void keepsARunWhileOneThatItStartedMayStillRun() throws Exception {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(text("Helped"))).build();
        RunId caller = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}")), text("Done")))
                .tools(helper.asTool("Helps")).build().run("a").run();
        RunId nested = childOf(caller);
        List<JournalEntry> journal = store.read(nested);
        store.delete(nested);
        store.append(nested, 0, journal.subList(0, journal.size() - 1));

        assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L), retention.deleteRun(caller).kept());
        assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L),
                retention.deleteFinishedBefore(afterNow()).kept());

        store.delete(nested);
        store.append(nested, 0, journal.subList(0, journal.size() - 1).stream()
                .map(entry -> new JournalEntry(entry.sequence(), entry.at().minusSeconds(3600),
                        entry.formatVersion(), entry.type(), entry.dataJson())).toList());
        assertEquals(2, retention.deleteRun(caller).runs());
        assertFalse(store.exists(nested));
    }

    /** Marked, and then the process ended. The mark is newer than the time asked for. */
    @Test
    void finishesADeletionThatStopped() throws Exception {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("One"), text("Two"))).build();
        agent.run("a", turn);
        agent.run("b", turn);
        for (int stopAt = 1; stopAt <= 2; stopAt++) {
            int[] left = {stopAt};
            assertThrows(IllegalStateException.class, () -> new Conversations(store)
                    .delete(id, run -> {
                        if (--left[0] == 0) {
                            throw new IllegalStateException("The process died");
                        }
                    }));
        }

        assertEquals(1, retention.dryRun().deleteFinishedBefore(Instant.EPOCH).conversations());
        assertEquals(1, retention.deleteFinishedBefore(Instant.EPOCH).conversations());
        assertTrue(new Conversations(store).read(id).isEmpty());
    }

    @Test
    void neverTakesALogForARun() throws Exception {
        String data = "{}";
        for (String type : List.of("server_run_accepted", "another_application")) {
            store.append(new RunId(type), 0, List.of(
                    new JournalEntry(0, Instant.EPOCH, 1, type, data),
                    new JournalEntry(1, Instant.EPOCH, 1, "run_finished", data)));
        }
        store.append(new RunId("newer"), 0, List.of(
                new JournalEntry(0, Instant.EPOCH, 99, "run_started", data),
                new JournalEntry(1, Instant.EPOCH, 1, "run_finished", data)));
        store.append(new RunId("langbraid-server/run/x"), 0, List.of(
                new JournalEntry(0, Instant.EPOCH, 1, "server_run_accepted", data)));
        RunId log = new RunId("langbraid-conversation/" + id);
        agent(ScriptedModel.byTurn(text("One"))).build().run("a", turn);

        assertEquals(new RetentionReport(1, 1,
                        Map.of(KeptReason.NOT_A_RUN, 2L, KeptReason.UNREADABLE, 1L)),
                retention.deleteFinishedBefore(afterNow()));

        assertFalse(store.exists(log));
        for (String kept : List.of(
                "server_run_accepted", "another_application", "newer", "langbraid-server/run/x")) {
            assertTrue(store.exists(new RunId(kept)), kept);
            assertEquals(0, retention.deleteRun(new RunId(kept)).runs(), kept);
        }
    }

    @Test
    void deletesContentOfEveryAgentFromDisk(@TempDir Path directory) throws Exception {
        FileContentStore files = new FileContentStore(directory);
        InMemoryContentStore memory = new InMemoryContentStore();
        ContextPolicy policy = ContextPolicy.defaults().withResultSize(2048, 512);
        Tool large = Tools.of("large", "Returns much", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> "secret ".repeat(1000));
        ScriptedReply call = toolCalls(toolCall("1", "large", "{\"id\":\"1\"}"));
        Agent<String> helper = Agent.builder("helper").tools(large).contentStore(files)
                .contextPolicy(policy).model(ScriptedModel.byTurn(call, text("Helped"))).build();
        Graph<Item> graph = Graph.builder("graph", Item.class)
                .agent("help", helper, Item::id, (item, answer) -> item)
                .start("help").edge("help", Graph.END).store(store).build();
        Agent<String> agent = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "large", "{\"id\":\"1\"}"),
                        toolCall("2", "graph", "{\"id\":\"1\"}")), text("Done")))
                .tools(large, graph.asTool("Helps")).contentStore(memory).contextPolicy(policy)
                .build();
        RunId run = agent.run("a").run();
        assertEquals(2, agent.contentStores().size());
        assertEquals(List.of(files), graph.contentStores());
        assertTrue(isOnDisk(directory, "secret"));

        assertEquals(Map.of(KeptReason.HAS_CONTENT, 1L), retention.deleteRun(run).kept());
        assertTrue(store.exists(run));
        List<RunId> told = new ArrayList<>();
        Retention all = retention.withBeforeRun(each -> {
            assertTrue(store.exists(each));
            told.add(each);
        });
        for (var contents : agent.contentStores()) {
            all = all.withContent(contents);
        }
        assertEquals(3, all.deleteRun(run).runs());

        assertEquals(3, told.size());
        assertEquals(run, told.getLast(), "after the runs it started");
        assertFalse(isOnDisk(directory, "secret"));
        try (Stream<Path> left = Files.list(directory)) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void asksForIdsIfTheStoreCannotList() {
        RunStore old = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                store.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }

            @Override
            public void delete(RunId run) {
                store.delete(run);
            }
        };
        RunId run = agent(ScriptedModel.byTurn(text("One"))).build().run("a").run();
        Retention byId = new Retention(old);

        assertThrows(UnsupportedOperationException.class,
                () -> byId.deleteFinishedBefore(Instant.now().plusSeconds(1)));
        assertTrue(store.exists(run));
        assertEquals(1, byId.deleteRun(run).runs());
    }

    /** 100,000 runs, of which it never holds more than a page. */
    @Test
    void deletesManyRunsAPageAtATime() throws Exception {
        int count = 100_000;
        RunId sample = agent(ScriptedModel.byTurn(text("One"))).build().run("a").run();
        List<JournalEntry> journal = store.read(sample);
        for (int i = 0; i < count; i++) {
            store.append(new RunId("run-" + i), 0, journal);
        }
        int[] largest = {0};
        RunStore paging = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                throw new AssertionError();
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }

            @Override
            public void delete(RunId run) {
                store.delete(run);
            }

            @Override
            public List<JournalEnd> listByLastEntry(
                    String type, Instant before, JournalEnd after, int limit) {
                largest[0] = Math.max(largest[0], limit);
                return store.listByLastEntry(type, before, after, limit);
            }
        };

        assertEquals(count + 1, new Retention(paging).deleteFinishedBefore(afterNow()).runs());

        assertTrue(largest[0] <= 1000, "page of " + largest[0]);
        assertEquals(List.of(), store.listByLastEntry("run_finished", afterNow(), null, 1));
    }

    /** Adds a turn to the conversation and ends the process before its run starts. */
    private void startWithoutRunning() {
        RunStore dying = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                if (entries.getFirst().type().equals("run_started")) {
                    throw new IllegalStateException("The process died");
                }
                store.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };
        Agent<String> agent = agent(ScriptedModel.of()).store(dying).build();
        assertThrows(RuntimeException.class, () -> agent.run("lost", turn));
    }

    private static boolean isOnDisk(Path directory, String text) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                if (Files.readString(file).contains(text)) {
                    return true;
                }
            }
        }
        return false;
    }

    private RunId childOf(RunId caller) {
        String data = store.read(caller).stream()
                .filter(entry -> entry.type().equals("agent_called")).findFirst().orElseThrow()
                .dataJson();
        return new RunId(data.replaceAll(".*\"childRunId\":\"([^\"]+)\".*", "$1"));
    }

    private static void approve(Agent<String> agent, RunId run) {
        RunResult.AwaitingDecision<String> waiting =
                (RunResult.AwaitingDecision<String>) agent.resume(run);
        assertInstanceOf(RunResult.Completed.class,
                agent.resume(run, List.of(waiting.pending().getFirst().approve("ana"))));
    }

    /** A time that is after everything so far and before everything that follows. */
    private static Instant afterNow() throws InterruptedException {
        Thread.sleep(2);
        Instant now = Instant.now();
        Thread.sleep(2);
        return now;
    }

    private AgentBuilder<String> agent(ChatModel model) {
        return Agent.builder("agent").model(model).store(store);
    }

    private static Tool save() {
        return Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> "saved");
    }
}
