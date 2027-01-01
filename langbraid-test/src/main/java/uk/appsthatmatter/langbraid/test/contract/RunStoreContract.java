// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.GraphBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.conversation.Conversation;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationTurn;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.retention.KeptReason;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * Tests that any {@link RunStore} must pass, including crash tests: the run is stopped around
 * every journal write and then resumed, and a {@code SIDE_EFFECT} tool must never run twice
 * without a person deciding so.
 *
 * <pre>{@code
 * class MyStoreTest extends RunStoreContract {
 *     protected RunStore store() { return new MyStore(dataSource); }
 * }
 * }</pre>
 */
@Timeout(60)
public abstract class RunStoreContract {

    private static final String ANSWER = "Done";
    /** Starts the runs of the crash tests. */
    private static final RunOptions OWNER =
            RunOptions.defaults().withUser("owner").withTenant("acme");
    /** Resumes and approves them. The runs must still work for their owner. */
    private static final RunOptions APPROVER =
            RunOptions.defaults().withUser("tester").withTenant("other");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Returns the store to test. It may be shared between tests: each uses its own runs. */
    protected abstract RunStore store();

    /**
     * Returns where to save large results in the crash tests. Override it to test a run store
     * together with the content store that it is used with.
     */
    protected ContentStore contentStore() {
        return new InMemoryContentStore();
    }

    @Test
    void readsBackWhatWasAppended() {
        RunStore store = store();
        RunId run = RunId.random();
        List<JournalEntry> entries = List.of(entry(0, "first"), entry(1, "second"));
        store.append(run, 0, entries);
        store.append(run, 2, List.of(entry(2, "third")));
        List<JournalEntry> read = store.read(run);
        assertEquals(3, read.size());
        assertEquals(entries, read.subList(0, 2));
        assertEquals(entry(2, "third"), read.get(2));
    }

    @Test
    void keepsEveryFieldUnchanged() {
        RunStore store = store();
        RunId run = RunId.random();
        String data = "{\"text\":\"caf\u00e9 \u2603 \\\"quoted\\\" \\n\",\"z\":1,\"a\":[2.50,null]}";
        JournalEntry entry = new JournalEntry(
                0, Instant.parse("2026-12-15T10:15:30.123456Z"), 7, "some_type", data);
        store.append(run, 0, List.of(entry));
        assertEquals(List.of(entry), store.read(run));
    }

    @Test
    void returnsNothingForAnUnknownRun() {
        assertEquals(List.of(), store().read(RunId.random()));
    }

    @Test
    void refusesAnAppendAtTheWrongPosition() {
        RunStore store = store();
        RunId run = RunId.random();
        store.append(run, 0, List.of(entry(0, "first")));
        assertThrows(ConflictException.class,
                () -> store.append(run, 0, List.of(entry(0, "again"))));
        assertThrows(ConflictException.class,
                () -> store.append(run, 2, List.of(entry(2, "gap"), entry(3, "gap"))));
        assertEquals(List.of(entry(0, "first")), store.read(run));
    }

    /** A grouped append that conflicts leaves nothing behind, even if only its start overlaps. */
    @Test
    void savesAllOfAnAppendOrNone() {
        RunStore store = store();
        RunId run = RunId.random();
        store.append(run, 0, List.of(entry(0, "a"), entry(1, "b"), entry(2, "c")));
        assertThrows(ConflictException.class, () -> store.append(
                run, 2, List.of(entry(2, "x"), entry(3, "y"), entry(4, "z"))));
        assertThrows(ConflictException.class, () -> store.append(
                run, 4, List.of(entry(4, "x"), entry(5, "y"))));
        assertEquals(List.of(entry(0, "a"), entry(1, "b"), entry(2, "c")), store.read(run));
        store.append(run, 3, List.of(entry(3, "d"), entry(4, "e")));
        assertEquals(5, store.read(run).size());
    }

    @Test
    void checksThePositionOfAnEmptyAppend() {
        RunStore store = store();
        RunId run = RunId.random();
        store.append(run, 0, List.of());
        assertFalse(store.exists(run));
        assertThrows(ConflictException.class, () -> store.append(run, 1, List.of()));
        store.append(run, 0, List.of(entry(0, "first")));
        store.append(run, 1, List.of());
        assertThrows(ConflictException.class, () -> store.append(run, 0, List.of()));
        assertEquals(List.of(entry(0, "first")), store.read(run));
    }

    @Test
    void knowsWhichRunsExist() {
        RunStore store = store();
        RunId run = RunId.random();
        assertFalse(store.exists(run));
        store.append(run, 0, List.of(entry(0, "first")));
        assertTrue(store.exists(run));
        assertFalse(store.exists(RunId.random()));
    }

    @Test
    void readsFromTheLastEntryOfAType() {
        RunStore store = store();
        RunId run = RunId.random();
        List<JournalEntry> entries = List.of(
                entry(0, "start", "a"), entry(1, "mark", "b"), entry(2, "other", "c"),
                entry(3, "mark", "d"), entry(4, "other", "e"), entry(5, "end", "f"));
        store.append(run, 0, entries);
        // Another run's entries never count.
        store.append(RunId.random(), 0, List.of(entry(0, "absent", "g")));

        assertEquals(entries.subList(3, 6), store.readFromLast(run, "mark"));
        assertEquals(entries.subList(5, 6), store.readFromLast(run, "end"));
        assertEquals(entries, store.readFromLast(run, "start"));
        assertEquals(List.of(), store.readFromLast(run, "absent"));
        assertEquals(List.of(), store.readFromLast(RunId.random(), "mark"));
    }

    /** Skipped for a store that doesn't support deleting. */
    @Test
    void deletesOneRunCompletely() {
        RunStore store = store();
        RunId run = RunId.random();
        RunId other = RunId.random();
        try {
            store.delete(run);
        } catch (UnsupportedOperationException e) {
            abort("The store doesn't delete runs");
        }
        store.append(run, 0, List.of(entry(0, "first"), entry(1, "second")));
        store.append(other, 0, List.of(entry(0, "other")));

        store.delete(run);

        assertFalse(store.exists(run));
        assertEquals(List.of(), store.read(run));
        assertEquals(List.of(), store.readFromLast(run, "test"));
        assertEquals(List.of(entry(0, "other")), store.read(other));
        assertThrows(ConflictException.class,
                () -> store.append(run, 2, List.of(entry(2, "late"))));
        store.append(run, 0, List.of(entry(0, "again")));
        assertEquals(List.of(entry(0, "again")), store.read(run));
    }

    /** Skipped for a store that doesn't support deleting. */
    @Test
    void deletesAJournalOnlyIfItStillEndsTheSame() {
        RunStore store = store();
        RunId run = RunId.random();
        try {
            store.delete(run);
        } catch (UnsupportedOperationException e) {
            abort("The store doesn't delete runs");
        }
        assertFalse(store.deleteIfLast(run, entry(0, "first")));
        store.append(run, 0, List.of(entry(0, "first"), entry(1, "second")));

        assertFalse(store.deleteIfLast(run, entry(0, "first")));
        assertFalse(store.deleteIfLast(run, entry(1, "another_type", "second")));
        assertFalse(store.deleteIfLast(run, new JournalEntry(
                1, Instant.EPOCH.plusSeconds(77), 1, "test", entry(1, "second").dataJson())));
        assertEquals(2, store.read(run).size());
        assertTrue(store.deleteIfLast(run, store.read(run).getLast()));
        assertFalse(store.exists(run));
    }

    /** Skipped for a store that doesn't support listing. */
    @ParameterizedTest
    @ValueSource(strings = {"run_finished", "some_other_type"})
    void listsJournalsByTheirLastEntry(String type) {
        RunStore store = store();
        // A time of its own, because the store can have other journals.
        Instant start = Instant.parse("1990-01-01T00:00:00Z")
                .plusMillis(ThreadLocalRandom.current().nextLong(1L << 38));
        JournalEnd from = new JournalEnd(new RunId(""), start);
        try {
            store.listByLastEntry(type, start, null, 1);
        } catch (UnsupportedOperationException e) {
            abort("The store doesn't list runs");
        }
        Set<RunId> expected = new HashSet<>();
        for (int i = 0; i < 7; i++) {
            RunId run = new RunId("listed-" + i + RunId.random());
            expected.add(run);
            // Some at the same time, so that only the ID tells where a page ended.
            store.append(run, 0, List.of(entryAt(0, start, "begun"),
                    entryAt(1, start.plusSeconds(1 + i / 3), type)));
        }
        RunId goesOn = RunId.random();
        store.append(goesOn, 0, List.of(
                entryAt(0, start.plusSeconds(1), type), entryAt(1, start.plusSeconds(2), "more")));
        RunId later = RunId.random();
        store.append(later, 0, List.of(entryAt(0, start.plusSeconds(5), type)));

        for (boolean delete : List.of(false, true)) {
            List<JournalEnd> found = new ArrayList<>();
            List<JournalEnd> page = null;
            while (page == null || !page.isEmpty()) {
                page = store.listByLastEntry(type, start.plusSeconds(5),
                        page == null ? from : page.getLast(), 2);
                assertTrue(page.size() <= 2);
                found.addAll(page);
                if (delete) {
                    try {
                        page.forEach(end -> store.delete(end.run()));
                    } catch (UnsupportedOperationException e) {
                        return;
                    }
                }
            }
            assertEquals(7, found.size(), found::toString);
            assertEquals(expected, found.stream().map(JournalEnd::run).collect(toSet()));
            List<Instant> times = found.stream().map(JournalEnd::at).toList();
            assertEquals(times.stream().sorted().toList(), times);
            assertEquals(start.plusSeconds(1), times.getFirst());
        }
        assertEquals(List.of(later), store.listByLastEntry(
                type, start.plusSeconds(6), from, 10).stream().map(JournalEnd::run).toList());
    }

    private static JournalEntry entryAt(long sequence, Instant at, String type) {
        return new JournalEntry(sequence, at, 1, type, "{}");
    }

    @Test
    void keepsRunsApart() {
        RunStore store = store();
        RunId first = RunId.random();
        RunId second = RunId.random();
        store.append(first, 0, List.of(entry(0, "first")));
        store.append(second, 0, List.of(entry(0, "second")));
        assertEquals(List.of(entry(0, "second")), store.read(second));
    }

    @Test
    void letsOneOfManyWritersWin() throws Exception {
        RunStore store = store();
        RunId run = RunId.random();
        int writers = 8;
        CyclicBarrier ready = new CyclicBarrier(writers);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            String name = "writer " + i;
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    ready.await();
                    store.append(run, 0, List.of(entry(0, name), entry(1, name)));
                    wins.incrementAndGet();
                } catch (ConflictException e) {
                    conflicts.incrementAndGet();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(1, wins.get());
        assertEquals(writers - 1, conflicts.get());
        List<JournalEntry> read = store.read(run);
        assertEquals(2, read.size());
        assertEquals(read.get(0).dataJson(), read.get(1).dataJson(), "one writer's entries");
    }

    @Test
    void letsOneOfTwoProcessesResumeARun() throws Exception {
        Effects effects = new Effects();
        RunStore store = store();
        RunResult<String> paused = approvalAgent(store, effects).run("Go");
        RunId run = paused.run();
        PendingDecision pending =
                ((RunResult.AwaitingDecision<String>) paused).pending().getFirst();

        // Both processes read the journal before either writes.
        CountDownLatch bothRead = new CountDownLatch(2);
        RunStore slow = new RunStore() {
            @Override
            public void append(RunId id, long expected, List<JournalEntry> entries) {
                try {
                    bothRead.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                store.append(id, expected, entries);
            }

            @Override
            public List<JournalEntry> read(RunId id) {
                List<JournalEntry> entries = store.read(id);
                bothRead.countDown();
                return entries;
            }

            @Override
            public boolean exists(RunId id) {
                return store.exists(id);
            }

            @Override
            public List<JournalEntry> readFromLast(RunId id, String type) {
                return store.readFromLast(id, type);
            }

            @Override
            public void delete(RunId id) {
                store.delete(id);
            }
        };
        List<Object> outcomes = new CopyOnWriteArrayList<>();
        List<Thread> workers = new ArrayList<>();
        for (String person : List.of("ann", "bob")) {
            workers.add(Thread.ofVirtual().start(() -> {
                try {
                    outcomes.add(approvalAgent(slow, effects)
                            .resume(run, List.of(pending.approve(person))));
                } catch (ConflictException e) {
                    outcomes.add(e);
                }
            }));
        }
        for (Thread worker : workers) {
            worker.join();
        }
        assertEquals(1, outcomes.stream().filter(ConflictException.class::isInstance).count(),
                outcomes::toString);
        assertEquals(1, outcomes.stream().filter(RunResult.Completed.class::isInstance).count(),
                outcomes::toString);
        assertEquals(1, effects.count("send"));
    }

    static List<Arguments> crashPoints() {
        List<Arguments> points = new ArrayList<>();
        for (Scenario scenario : Scenario.values()) {
            for (CrashingStore.When when : CrashingStore.When.values()) {
                points.add(Arguments.of(scenario, when));
            }
        }
        return points;
    }

    /** Crashes at every append in turn, until a run completes without crashing. */
    @ParameterizedTest(name = "{0}, crash {1}")
    @MethodSource("crashPoints")
    void neverRepeatsASideEffectSilently(Scenario scenario, CrashingStore.When when)
            throws Exception {
        int crashes = 0;
        for (int crashAt = 0; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            Outcome outcome = drive(scenario, store, effects);
            String at = scenario + ", crash at append " + crashAt + " " + when;
            assertEquals(ANSWER, outcome.result().output(), at);
            assertTrue(effects.count("send") <= 1, at + ": sent " + effects.count("send"));
            if (effects.count("send") == 0) {
                assertTrue(outcome.unknownOutcomes() > 0, at + ": never sent, and nobody asked");
            }
            assertEquals(1, effects.keys("upsert").size(), at + ": " + effects.keys("upsert"));
            assertTrue(effects.count("lookup") >= 1, at);
            assertEquals(scenario.usage(), outcome.result().usage(), at);
            RunRecord record = scenario.agent(store, effects).runRecord(outcome.result().run());
            assertTrue(record.toJson().contains("\"status\":\"completed\""), at);
            assertEquals(Set.of("owner at acme"), effects.workedFor(), at);
            assertTrue(record.toJson().contains("\"user\":\"owner\",\"tenant\":\"acme\""), at);
            if (!store.crashed()) {
                break;
            }
            crashes++;
        }
        assertTrue(crashes > 5, "Too few crash points: " + crashes);
    }

    /**
     * Crashes after the side-effect tool ran but before its result was saved, so nobody knows
     * whether it took effect. The run asks a person instead of sending again.
     *
     * <p>The crash tests above may miss this point: parallel tools save their starts and
     * results in whatever order their threads run.
     */
    @ParameterizedTest
    @EnumSource(Scenario.class)
    void asksBeforeRepeatingASideEffectWithAnUnknownOutcome(Scenario scenario) throws Exception {
        Effects effects = new Effects();
        CrashingStore store = CrashingStore.after(store(), () -> effects.count("send") > 0);
        Outcome outcome = drive(scenario, store, effects);
        assertTrue(store.crashed(), "The store never crashed");
        assertEquals(ANSWER, outcome.result().output());
        assertEquals(1, effects.count("send"));
        assertEquals(1, outcome.unknownOutcomes());
        assertEquals(1, effects.keys("upsert").size(), effects.keys("upsert")::toString);
    }

    static List<Arguments> graphCrashPoints() {
        List<Arguments> points = new ArrayList<>();
        for (GraphScenario scenario : GraphScenario.values()) {
            for (CrashingStore.When when : CrashingStore.When.values()) {
                points.add(Arguments.of(scenario, when));
            }
        }
        return points;
    }

    /**
     * Runs a graph with a loop and two parallel branches, one of which may wait for a
     * decision, and crashes at every append in turn, until a run completes without crashing.
     */
    @ParameterizedTest(name = "{0}, crash {1}")
    @MethodSource("graphCrashPoints")
    @Timeout(180)
    void neverRepeatsASideEffectSilentlyInAGraph(GraphScenario scenario, CrashingStore.When when)
            throws Exception {
        int crashes = 0;
        for (int crashAt = 0; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            GraphOutcome outcome = driveGraph(scenario, store, effects);
            String at = scenario + ", crash at append " + crashAt + " " + when;
            assertEquals(new Job("1", ROUNDS), outcome.result().output(), at);
            assertTrue(effects.count("send") <= 1, at + ": sent " + effects.count("send"));
            if (effects.count("send") == 0) {
                assertTrue(outcome.unknownOutcomes() > 0, at + ": never sent, and nobody asked");
            }
            assertEquals(1, effects.keys("upsert").size(), at + ": " + effects.keys("upsert"));
            assertTrue(effects.count("lookup") >= 1, at);
            RunRecord record = scenario.graph(store, effects).runRecord(outcome.result().run());
            assertTrue(record.toJson().contains("\"status\":\"completed\""), at);
            assertEquals(Set.of("owner at acme"), effects.workedFor(), at);
            assertTrue(record.toJson().contains("\"user\":\"owner\",\"tenant\":\"acme\""), at);
            if (!store.crashed()) {
                break;
            }
            crashes++;
        }
        assertTrue(crashes > 10, "Too few crash points: " + crashes);
    }

    /**
     * Holds a conversation of several turns and crashes at every append in turn. A new process
     * continues it, and the model must be sent exactly what it would have been without a crash.
     */
    @ParameterizedTest(name = "crash {0}")
    @EnumSource(CrashingStore.When.class)
    @Timeout(180)
    void continuesAConversationInAnotherProcess(CrashingStore.When when) {
        List<Message> uncrashed = null;
        for (int crashAt = -1; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            ConversationId conversation = ConversationId.random();
            String at = "crash at append " + crashAt + " " + when;
            RunId last = null;
            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            for (int turn = 0; turn < TURNS; turn++) {
                last = converse(store, conversation, turn, effects, requests, at);
            }
            List<Message> sent = requests.getLast().messages();
            if (uncrashed == null) {
                uncrashed = sent;
                assertEquals(TURNS * 4 - 1, sent.size());
            }
            assertEquals(uncrashed, sent, at);
            assertEquals(TURNS, effects.keys("upsert").size(), at);
            assertEquals(Set.of("owner at acme"), effects.workedFor(), at);
            Conversation read = new Conversations(store).read(conversation).orElseThrow();
            assertEquals(TURNS, read.turns().stream()
                    .filter(ConversationTurn::started).count(), at);
            assertEquals(last, read.turns().getLast().run(), at);
            assertTrue(read.belongsTo("owner", "acme"), at);
            RunResult<String> result =
                    conversationAgent(store, effects, requests).resume(last);
            assertEquals(CACHED.plus(CACHED), result.usage(), at + ": usage is per turn");
            if (crashAt >= 0 && !store.crashed()) {
                assertTrue(crashAt > TURNS * 8, "Too few crash points: " + crashAt);
                break;
            }
        }
    }

    private static final int TURNS = 3;

    /** Takes one turn to its end, in new processes if one crashes, and returns its run. */
    private static RunId converse(CrashingStore store, ConversationId conversation, int turn,
            Effects effects, List<ChatRequest> requests, String at) {
        return converse(process -> conversationAgent(process, effects, requests),
                store, conversation, turn, effects, at);
    }

    private static RunId converse(Function<RunStore, Agent<String>> process, CrashingStore store,
            ConversationId conversation, int turn, Effects effects, String at) {
        RunOptions options = OWNER.withConversation(conversation);
        for (int restarts = 0; restarts < 3; restarts++) {
            Agent<String> agent = process.apply(store.process());
            try {
                RunResult<String> result;
                if (startedTurns(store, conversation) > turn) {
                    RunId run = new Conversations(store).read(conversation).orElseThrow()
                            .turns().getLast().run();
                    if (!store.read(run).getLast().endsRun()) {
                        assertEquals(run, assertThrows(ConversationBusyException.class,
                                () -> agent.run("Too soon", options), at).run(), at);
                    }
                    result = agent.resume(run, List.of(), APPROVER);
                } else {
                    result = agent.run("Turn " + turn, options);
                }
                while (result instanceof RunResult.AwaitingDecision<String> waiting) {
                    result = agent.resume(waiting.run(), waiting.pending().stream()
                            .map(pending -> decide(pending, effects)).toList(), APPROVER);
                }
                assertEquals(ANSWER, ((RunResult.Completed<String>) result).output(), at);
                return result.run();
            } catch (CrashingStore.Crash crash) {
                store.restart();
            }
        }
        throw new AssertionError("The turn did not complete after a crash");
    }

    private static Decision decide(PendingDecision pending, Effects effects) {
        if (pending.reason() == PendingDecision.Reason.OUTCOME_UNKNOWN) {
            effects.unknownOutcomes.incrementAndGet();
            return pending.reject("tester", "it may have been sent");
        }
        return pending.approve("tester");
    }

    private static long startedTurns(RunStore store, ConversationId conversation) {
        return new Conversations(store).read(conversation).stream()
                .flatMap(read -> read.turns().stream())
                .filter(ConversationTurn::started)
                .count();
    }

    /** In every turn, thinks, upserts once that is approved, and answers. */
    private static Agent<String> conversationAgent(
            RunStore store, Effects effects, List<ChatRequest> requests) {
        ProviderData signature = new ProviderData("test", "{\"signature\":\"s\"}");
        List<ScriptedReply> replies = new ArrayList<>();
        for (int turn = 0; turn < TURNS; turn++) {
            replies.add(ScriptedReply.message(StopReason.TOOL_CALLS,
                    new Part.Reasoning("Thinking", signature),
                    ScriptedReply.toolCall("call" + turn, "upsert", "{\"id\":\"1\"}"))
                    .withUsage(CACHED));
            replies.add(ScriptedReply.text(ANSWER).withUsage(CACHED));
        }
        return Agent.builder("crash-test")
                .model(ScriptedModel.byTurn(replies.toArray(ScriptedReply[]::new)))
                .interceptModel((request, context, next) -> {
                    requests.add(request);
                    return next.proceed(request);
                })
                .tools(effects.tool("upsert", ToolEffect.IDEMPOTENT))
                .requireApproval("upsert")
                .store(store)
                .build();
    }

    /**
     * Crashes at every append in turn while an agent gets large results, including after a result
     * was saved but before the journal refers to it. The model must be sent the same as without a
     * crash, and the journal never holds a large result.
     */
    @ParameterizedTest(name = "crash {0}")
    @EnumSource(CrashingStore.When.class)
    @Timeout(180)
    void keepsLargeResultsOutOfTheJournal(CrashingStore.When when) throws Exception {
        ContentStore contents = contentStore();
        Map<Integer, ChatRequest> uncrashed = null;
        int savedBeforeTheJournal = 0;
        for (int crashAt = -1; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            Map<Integer, ChatRequest> requests = new ConcurrentHashMap<>();
            String at = "crash at append " + crashAt + " " + when;
            RunResult.Completed<String> result =
                    driveLargeResults(store, contents, effects, requests, at);
            assertEquals(ANSWER, result.output(), at);
            assertEquals(CACHED.plus(CACHED).plus(CACHED), result.usage(), at);
            assertTrue(effects.count("send") <= 1, at);
            if (crashAt == -1) {
                uncrashed = Map.copyOf(requests);
                assertEquals(3, uncrashed.size());
                // The usage of the second call is too low to be believed, so the third is
                // estimated in full and is near the budget as well.
                assertEquals(2, effects.counted.get(), "two calls are near the budget");
                assertTrue(text(uncrashed.get(5)).contains("Bytes 1000 to 1500 of " + LARGE));
            } else if (effects.unknownOutcomes.get() == 0) {
                // Otherwise the model is told that nobody knows whether it was sent.
                assertEquals(messages(uncrashed), messages(requests), at);
            }
            if (store.crashed() && when == CrashingStore.When.BEFORE_SAVING
                    && store.crashedEntry().type().equals("tool_finished")) {
                savedBeforeTheJournal++;
            }
            checkLargeResults(store, contents, result.run(), at);
            if (crashAt >= 0 && !store.crashed()) {
                assertTrue(crashAt > 15, "Too few crash points: " + crashAt);
                break;
            }
        }
        if (when == CrashingStore.When.BEFORE_SAVING) {
            assertTrue(savedBeforeTheJournal >= 3, "never crashed after saving the content");
        }
    }

    /**
     * Crashes at every append in turn while an agent summarises its conversation more than once.
     * In between it uses another agent, and both do something that needs approval. The models
     * must be sent the same as without a crash, and no summary that was saved is asked for again.
     */
    @ParameterizedTest(name = "crash {0}")
    @EnumSource(CrashingStore.When.class)
    @Timeout(180)
    void goesOnFromASummary(CrashingStore.When when) throws Exception {
        Set<ChatRequest> uncrashed = null;
        for (int crashAt = -1; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            String at = "crash at append " + crashAt + " " + when;
            Outcome outcome = drive(
                    process -> longAgent(process, effects, requests), store, effects);
            RunId run = outcome.result().run();
            assertEquals(ANSWER, outcome.result().output(), at);
            for (String effect : List.of("send", "publish")) {
                assertTrue(effects.count(effect) <= 1, at + ": " + effect + " twice");
                assertTrue(effects.count(effect) == 1 || outcome.unknownOutcomes() > 0,
                        at + ": " + effect + " never ran, and nobody asked");
            }
            assertEquals(1, effects.keys("upsert").size(), at);
            assertEquals(Set.of("owner at acme"), effects.workedFor(), at);

            List<String> children = new ArrayList<>();
            int finished = finishedCalls(store, run, children);
            assertEquals(CACHED.inputTokens() * finished, outcome.result().usage().inputTokens(),
                    at + ": usage of calls before a summary");
            long repeated = requests.size() - Set.copyOf(requests).size();
            boolean answerLost = store.crashed() && when == CrashingStore.When.BEFORE_SAVING
                    && store.crashedEntry().type().equals("model_call_finished");
            assertEquals(answerLost ? 1 : 0, repeated, at + ": asked again");
            long segments = store.read(run).stream()
                    .filter(entry -> entry.type().equals("segment_started")).count();
            // A rejected step has a short result, which can save a summary.
            assertTrue(segments >= (outcome.unknownOutcomes() == 0 ? 2 : 1),
                    at + ": segments " + segments);
            if (uncrashed == null) {
                uncrashed = Set.copyOf(requests);
            } else if (outcome.unknownOutcomes() == 0) {
                // Otherwise the model is told that nobody knows what happened.
                assertEquals(uncrashed, Set.copyOf(requests), at);
            }
            // The run of the other agent started before the last summary.
            assertEquals(1, children.size(), at);
            String record = longAgent(store, effects, requests).runRecord(run).toJson();
            assertTrue(record.contains(children.getFirst()), at);
            if (crashAt >= 0 && !store.crashed()) {
                assertTrue(crashAt > 30, "Too few crash points: " + crashAt);
                break;
            }
        }
    }

    /**
     * Crashes at every append in turn while an agent loads two skills at once, uses their tools,
     * one of which needs approval, summarises its conversation, and goes on in a second turn. The
     * model must be sent the same as without a crash, with every added tool in the same place.
     *
     * @param additions whether the model accepts tools that are added to a conversation
     */
    @ParameterizedTest(name = "crash {0}, tools can be added: {1}")
    @CsvSource({"BEFORE_SAVING, true", "BEFORE_SAVING, false",
            "AFTER_SAVING, true", "AFTER_SAVING, false"})
    @Timeout(180)
    void keepsLoadedSkillsInAnotherProcess(CrashingStore.When when, boolean additions) {
        Set<ChatRequest> uncrashed = null;
        for (int crashAt = -1; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            ConversationId conversation = ConversationId.random();
            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            String at = "crash at append " + crashAt + " " + when;
            List<RunId> runs = new ArrayList<>();
            for (int turn = 0; turn < SKILL_PLANS.size(); turn++) {
                runs.add(converse(process -> skillsAgent(process, effects, requests, additions),
                        store, conversation, turn, effects, at));
            }
            int unknown = effects.unknownOutcomes.get();
            assertTrue(effects.count("refund") <= 1, at + ": refund twice");
            assertTrue(effects.count("refund") == 1 || unknown > 0, at + ": never refunded");
            assertEquals(2, effects.keys("ship").size(), at);

            List<String> types = store.read(runs.getFirst()).stream()
                    .map(JournalEntry::type).toList();
            List<String> reasons = store.read(runs.getFirst()).stream()
                    .filter(entry -> entry.type().equals("segment_started"))
                    .map(entry -> Effects.data(entry).path("reason").asText()).toList();
            assertEquals(3, Collections.frequency(types, "skill_loaded"), at);
            assertEquals(additions ? 1 : 0, Collections.frequency(types, "tools_added"), at);
            assertEquals(additions ? 0 : 1, Collections.frequency(reasons, "TOOLS_ADDED"), at);
            assertTrue(unknown > 0 || reasons.contains("CONTEXT"), at + ": " + reasons);
            if (uncrashed == null) {
                uncrashed = Set.copyOf(requests);
                assertEquals(additions, requests.stream()
                        .anyMatch(request -> !request.toolAdditions().isEmpty()));
            } else if (unknown == 0) {
                // Otherwise the model is told that nobody knows what happened.
                assertEquals(uncrashed, Set.copyOf(requests), at);
            }
            if (crashAt >= 0 && !store.crashed()) {
                assertTrue(crashAt > 40, "Too few crash points: " + crashAt);
                break;
            }
        }
    }

    /**
     * What the agent with skills does in each turn, one step after another. A step names a tool,
     * or the skills to load.
     */
    private static final List<List<String>> SKILL_PLANS = List.of(
            List.of("billing shipping", "refund", "lookup", "lookup", "lookup", "lookup",
                    "billing", "ship"),
            List.of("lookup", "ship"));

    private static Agent<String> skillsAgent(RunStore store, Effects effects,
            List<ChatRequest> requests, boolean additions) {
        ChatModel model = planned(additions, SKILL_PLANS, "load_skill", "name",
                (turn, step, offered) -> assertEquals(
                        turn > 0 || step > 0, offered.containsAll(Set.of("refund", "ship")),
                        "offered in step " + step + " of turn " + turn + ": " + offered));
        return Agent.builder("crash-test")
                .model(recording(requests, model))
                .tools(effects.step("lookup", ToolEffect.READ_ONLY))
                .skills(Skills.of(
                        Skill.of("billing", "Use for refunds", "Refund once. ".repeat(20))
                                .withTools(effects.tool("refund", ToolEffect.SIDE_EFFECT)),
                        Skill.of("shipping", "Use for parcels", "Ship it")
                                .withTools(effects.tool("ship", ToolEffect.IDEMPOTENT))))
                .requireApproval("refund")
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1500))
                .compactor(Compactor.summarising())
                .store(store)
                .build();
    }

    /** Looks at the names of the tools that a call was sent. */
    private interface OfferedCheck {
        void accept(int turn, int step, Set<String> offered);
    }

    /**
     * A model that does what a plan says for each turn, and can summarise. A step that doesn't
     * name a tool that it has is done by calling {@code finder} with each of the step's words.
     */
    private static ChatModel planned(boolean additions, List<List<String>> plans, String finder,
            String argument, OfferedCheck check) {
        ModelInfo.Capability[] capabilities = additions
                ? ModelInfo.Capability.values()
                : new ModelInfo.Capability[] {
                        ModelInfo.Capability.TOOLS, ModelInfo.Capability.STRUCTURED_OUTPUT};
        ModelInfo info = ScriptedModel.of().withCapabilities(capabilities).info();
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                ScriptedReply reply = request.tools().isEmpty()
                        ? ScriptedReply.text("Summary " + request.hashCode())
                        : next(request);
                return reply.withUsage(CACHED).respond(request, onDelta);
            }

            /** Every call's ID says which turn and step it is of, so the last one is enough. */
            private ScriptedReply next(ChatRequest request) {
                Part last = request.messages().getLast().parts().getLast();
                int turn;
                int step;
                if (last instanceof Part.ToolResult result) {
                    String[] id = result.callId().split("-");
                    turn = Integer.parseInt(id[1]);
                    step = Integer.parseInt(id[2]) + 1;
                } else {
                    String input = ((Part.Text) last).text();
                    turn = Integer.parseInt(input.substring("Turn ".length()));
                    step = 0;
                }
                Set<String> offered = new HashSet<>();
                request.tools().forEach(tool -> offered.add(tool.name()));
                request.toolAdditions().forEach(
                        added -> added.tools().forEach(tool -> offered.add(tool.name())));
                check.accept(turn, step, offered);
                List<String> plan = plans.get(turn);
                if (step == plan.size()) {
                    return ScriptedReply.text(ANSWER);
                }
                String id = "s-" + turn + "-" + step;
                String tool = plan.get(step);
                if (offered.contains(tool)) {
                    return thinking(ScriptedReply.toolCall(
                            id, tool, "{\"id\":\"" + step + "\"}"));
                }
                return thinking(Arrays.stream(tool.split(" "))
                        .map(word -> ScriptedReply.toolCall(id + "-" + word, finder,
                                "{\"" + argument + "\":\"" + word + "\"}"))
                        .toArray(Part.ToolCall[]::new));
            }

            private static ScriptedReply thinking(Part.ToolCall... calls) {
                List<Part> parts = new ArrayList<>();
                parts.add(new Part.Reasoning(
                        "Thinking", new ProviderData("test", "{\"signature\":\"s\"}")));
                parts.addAll(List.of(calls));
                return ScriptedReply.message(
                        StopReason.TOOL_CALLS, parts.toArray(Part[]::new));
            }
        };
    }

    /**
     * Crashes at every append in turn while an agent gets some of its tools only when they are
     * chosen, uses them, one with approval, summarises its conversation, and goes on in a second
     * turn with one more tool. A choice that was saved is never made again.
     *
     * @param additions whether the model accepts tools that are added to a conversation
     * @param searches whether the model searches for the tools, or the application chooses them
     *     and never chooses the same twice
     */
    @ParameterizedTest(name = "crash {0}, tools can be added: {1}, the model searches: {2}")
    @CsvSource({"BEFORE_SAVING, true, true", "BEFORE_SAVING, false, true",
            "AFTER_SAVING, true, true", "AFTER_SAVING, false, true",
            "BEFORE_SAVING, true, false", "BEFORE_SAVING, false, false",
            "AFTER_SAVING, true, false", "AFTER_SAVING, false, false"})
    @Timeout(180)
    void keepsChosenToolsInAnotherProcess(
            CrashingStore.When when, boolean additions, boolean searches) {
        Set<ChatRequest> uncrashed = null;
        for (int crashAt = -1; ; crashAt++) {
            Effects effects = new Effects();
            CrashingStore store = new CrashingStore(store(), crashAt, when);
            ConversationId conversation = ConversationId.random();
            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            AtomicInteger asked = new AtomicInteger();
            String at = "crash at append " + crashAt + " " + when;
            List<JournalEntry> entries = new ArrayList<>();
            for (int turn = 0; turn < 2; turn++) {
                entries.addAll(store.read(converse(process -> choosingAgent(
                        process, effects, requests, additions, searches ? null : asked),
                        store, conversation, turn, effects, at)));
            }
            int unknown = effects.unknownOutcomes.get();
            assertTrue(effects.count("refund") <= 1, at + ": refund twice");
            assertTrue(effects.count("refund") == 1 || unknown > 0, at + ": never refunded");
            assertEquals(1, effects.keys("ship").size(), at);
            assertEquals(1, effects.keys("track").size(), at);
            assertTrue(unknown > 0 || requests.stream().anyMatch(
                    request -> request.messages().getFirst().text().contains("Summary ")), at);

            long choices = entries.stream()
                    .filter(entry -> entry.type().equals("tools_selected")).count();
            if (searches) {
                assertEquals(3, choices, at);
                if (uncrashed == null) {
                    uncrashed = Set.copyOf(requests);
                } else if (unknown == 0) {
                    // Otherwise the model is told that nobody knows what happened.
                    assertEquals(uncrashed, Set.copyOf(requests), at);
                }
            } else {
                // Only one that the crash kept from being saved had to be made again. The first of
                // a turn is saved with the start of its run, just after the conversation's log.
                int lost = asked.get() - (int) choices;
                boolean isUnsaved = when == CrashingStore.When.BEFORE_SAVING
                        || store.crashed() && store.crashedEntry().type().equals("conversation_turn");
                assertTrue(lost == 0 || lost == 1 && isUnsaved,
                        at + ": asked " + asked + " times for " + choices + " choices");
                Map<List<Message>, ChatRequest> sent = new HashMap<>();
                for (ChatRequest request : requests) {
                    ChatRequest same = sent.putIfAbsent(request.messages(), request);
                    assertTrue(same == null || same.equals(request),
                            at + ": a call was repeated with other tools");
                }
            }
            if (crashAt >= 0 && !store.crashed()) {
                assertTrue(crashAt > 30, "Too few crash points: " + crashAt);
                break;
            }
        }
    }

    /** @param asked counts how often the application had to choose, or null if the model searches */
    private static Agent<String> choosingAgent(RunStore store, Effects effects,
            List<ChatRequest> requests, boolean additions, AtomicInteger asked) {
        List<List<String>> plans = asked == null
                ? List.of(List.of("refund ship", "refund", "lookup", "lookup", "lookup", "lookup",
                        "ship"), List.of("track", "track"))
                : List.of(List.of("refund", "lookup", "lookup", "lookup", "lookup", "ship"),
                        List.of("track"));
        List<Tool> tools = new ArrayList<>(List.of(effects.step("lookup", ToolEffect.READ_ONLY),
                effects.tool("refund", ToolEffect.SIDE_EFFECT),
                effects.tool("ship", ToolEffect.IDEMPOTENT),
                effects.tool("track", ToolEffect.IDEMPOTENT)));
        for (int i = 0; i < 12; i++) {
            tools.add(effects.tool("spare" + i, ToolEffect.READ_ONLY));
        }
        ToolSelector selector = asked == null ? ToolSelector.search() : selection -> {
            int spare = asked.getAndIncrement();
            Part last = selection.messages().getLast().parts().getLast();
            if (last instanceof Part.Text text) {
                return List.of(text.text().equals("Turn 0") ? "refund" : "track", "spare" + spare);
            }
            return ((Part.ToolResult) last).toolName().equals("refund")
                    ? List.of("ship", "spare" + spare) : List.of();
        };
        return Agent.builder("crash-test")
                .model(recording(requests, planned(additions, plans, ToolSelector.SEARCH_TOOLS,
                        "query", (turn, step, offered) -> assertEquals(
                                turn > 0 && (asked != null || step > 0),
                                offered.contains("track"), offered::toString))))
                .tools(tools)
                .toolSelector(selector, "lookup")
                .requireApproval("refund")
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1200))
                .compactor(Compactor.summarising())
                .store(store)
                .build();
    }

    /** How many model calls a run finished, with those of the runs that it called. */
    private static int finishedCalls(RunStore store, RunId run, List<String> children) {
        int finished = 0;
        for (JournalEntry entry : store.read(run)) {
            if (entry.type().equals("model_call_finished")) {
                finished++;
            } else if (entry.type().equals("agent_called")) {
                String child = Effects.data(entry).path("childRunId").asText();
                // After a crash before it saved anything, another run was started instead.
                if (store.exists(new RunId(child)) && !children.contains(child)) {
                    children.add(child);
                    finished += finishedCalls(store, new RunId(child), children);
                }
            }
        }
        return finished;
    }

    /** The tools that the agent with a long conversation uses, one after another. */
    private static final List<String> LONG_PLAN = List.of("lookup", "upsert", "worker", "lookup",
            "publish", "lookup", "lookup", "lookup");
    private static final Pattern DONE = Pattern.compile("Step (\\d+) ok");

    private static Agent<String> longAgent(
            RunStore store, Effects effects, List<ChatRequest> requests) {
        Agent<String> worker = Agent.builder(WORKER)
                .model(recording(requests, ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(
                                ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}"))
                                .withUsage(CACHED),
                        ScriptedReply.text("Step 3 ok" + ".".repeat(800)).withUsage(CACHED))))
                .tools(effects.tool("send", ToolEffect.SIDE_EFFECT))
                .requireApproval("send")
                .store(store)
                .build();
        ScriptedModel info = ScriptedModel.byTurn(ScriptedReply.text(ANSWER));
        ChatModel model = new ChatModel() {
            @Override
            public ModelInfo info() {
                return info.info();
            }

            /** Does the step after the one that it was last told about. */
            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                ScriptedReply reply;
                if (request.tools().isEmpty()) {
                    reply = ScriptedReply.text("Summary " + request.hashCode());
                } else {
                    Part last = request.messages().getLast().parts().getLast();
                    int step = last instanceof Part.ToolResult result
                            ? step(request, result) : 0;
                    reply = step == LONG_PLAN.size()
                            ? ScriptedReply.text(ANSWER)
                            : ScriptedReply.toolCalls(ScriptedReply.toolCall(
                                    "step" + (step + 1), LONG_PLAN.get(step),
                                    LONG_PLAN.get(step).equals(WORKER)
                                            ? "{\"input\":\"3\"}"
                                            : "{\"id\":\"" + (step + 1) + "\"}"));
                }
                return reply.withUsage(CACHED).respond(request, onDelta);
            }

            /** A rejected step has no number in its result, but its call has. */
            private static int step(ChatRequest request, Part.ToolResult result) {
                Matcher done = DONE.matcher(result.content());
                return done.find() ? Integer.parseInt(done.group(1))
                        : Integer.parseInt(result.callId().substring("step".length()));
            }
        };
        return Agent.builder("crash-test")
                .model(recording(requests, model))
                .tools(effects.step("lookup", ToolEffect.READ_ONLY),
                        effects.step("upsert", ToolEffect.IDEMPOTENT),
                        effects.step("publish", ToolEffect.SIDE_EFFECT),
                        worker.asTool("Does the work"))
                .requireApproval("publish")
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1200))
                .compactor(Compactor.summarising())
                .store(store)
                .build();
    }

    private static ChatModel recording(List<ChatRequest> requests, ChatModel model) {
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return model.info();
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                requests.add(request);
                return model.chat(request, onDelta);
            }
        };
    }

    private static final int LARGE = 200_000;

    /** Every large result is in the content store, and every call has the sections it sent. */
    private static void checkLargeResults(
            RunStore store, ContentStore contents, RunId run, String at) {
        int references = 0;
        int messageCount = 0;
        Map<Integer, String> assembled = new HashMap<>();
        for (JournalEntry entry : store.read(run)) {
            assertTrue(entry.dataJson().length() < 10_000,
                    at + ": " + entry.type() + " has " + entry.dataJson().length());
            JsonNode data = Effects.data(entry);
            switch (entry.type()) {
                case "tool_finished" -> {
                    JsonNode content = data.path("content");
                    if (!content.isMissingNode()) {
                        references++;
                        assertEquals(LARGE, contents.read(run, new ContentRef(
                                content.path("id").asText(), content.path("size").asLong(),
                                content.path("sha256").asText())).length(), at);
                    }
                }
                case "model_call_started" -> {
                    assertEquals(messageCount, assembled.size(), at + ": a call has no context");
                    messageCount = data.path("messageCount").asInt() / 2 + 1;
                }
                case "context_assembled" -> {
                    ((ObjectNode) data).remove("callId");
                    String before = assembled.put(messageCount, data.toString());
                    assertTrue(before == null || before.equals(data.toString()),
                            at + ": decided again: " + before + " and " + data);
                }
                default -> { }
            }
        }
        assertTrue(references >= 2, at);
        assertEquals(3, assembled.size(), at);
    }

    private static RunResult.Completed<String> driveLargeResults(CrashingStore store,
            ContentStore contents, Effects effects, Map<Integer, ChatRequest> requests, String at)
            throws InterruptedException {
        RunId run = null;
        for (int restarts = 0; restarts < 3; restarts++) {
            Agent<String> agent = largeResultsAgent(store.process(), contents, effects, requests);
            try {
                RunResult<String> result = run == null
                        ? agent.run("Go", OWNER)
                        : agent.resume(run, List.of(), APPROVER);
                while (result instanceof RunResult.AwaitingDecision<String> waiting) {
                    result = agent.resume(waiting.run(), waiting.pending().stream()
                            .map(pending -> {
                                if (pending.reason() == PendingDecision.Reason.OUTCOME_UNKNOWN) {
                                    effects.unknownOutcomes.incrementAndGet();
                                    return pending.reject("tester", "it may have been sent");
                                }
                                return pending.approve("tester");
                            }).toList(), APPROVER);
                }
                return (RunResult.Completed<String>) result;
            } catch (CrashingStore.Crash crash) {
                effects.awaitTools(store);
                store.restart();
                run = store.firstRun();
            }
        }
        throw new AssertionError(at + ": the run did not complete after a crash");
    }

    /** Gets three large results, one after an approval, then reads on in one, then answers. */
    private static Agent<String> largeResultsAgent(RunStore store, ContentStore contents,
            Effects effects, Map<Integer, ChatRequest> requests) {
        ScriptedReply read = (request, onDelta) -> {
            Matcher id = Pattern.compile("with id ([0-9a-f]{32})").matcher(text(request));
            assertTrue(id.find());
            return ScriptedReply.toolCalls(ScriptedReply.toolCall("r", "read_result",
                    "{\"id\":\"" + id.group(1) + "\",\"offset\":1000,\"length\":500}"))
                    .withUsage(CACHED).respond(request, onDelta);
        };
        ScriptedModel script = ScriptedModel.byTurn(
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("a", "lookup", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("b", "upsert", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}"))
                        .withUsage(CACHED),
                read, ScriptedReply.text(ANSWER).withUsage(CACHED));
        ChatModel model = new ChatModel() {
            @Override
            public ModelInfo info() {
                return script.info();
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                ChatRequest before = requests.put(request.messages().size(), request);
                assertTrue(before == null || before.equals(request), "sent something else the second time");
                return script.chat(request, onDelta);
            }

            /** A different answer each time, so a decision that isn't remembered shows. */
            @Override
            public OptionalLong countTokens(ChatRequest request) {
                return OptionalLong.of(700 + effects.counted.incrementAndGet());
            }
        };
        return Agent.builder("crash-test")
                .model(model)
                .tools(effects.large("lookup", ToolEffect.READ_ONLY),
                        effects.large("upsert", ToolEffect.IDEMPOTENT),
                        effects.large("send", ToolEffect.SIDE_EFFECT))
                .requireApproval("send")
                .contextPolicy(ContextPolicy.defaults()
                        .withMaxInputTokens(780).withResultSize(2048, 512))
                .contentStore(contents)
                .store(store)
                .build();
    }

    private static String text(ChatRequest request) {
        StringBuilder text = new StringBuilder();
        for (Message message : request.messages()) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolResult result) {
                    text.append(result.content()).append('\n');
                }
            }
        }
        return text.toString();
    }

    private static Map<Integer, List<Message>> messages(Map<Integer, ChatRequest> requests) {
        Map<Integer, List<Message>> messages = new HashMap<>();
        requests.forEach((count, request) -> messages.put(count, request.messages()));
        return messages;
    }

    /** Turns started together, first in a new conversation and then in one with a turn. */
    @Test
    void letsOneOfTheTurnsStartedTogetherWin() throws Exception {
        RunStore store = store();
        int starters = 6;
        ConversationId conversation = ConversationId.random();
        for (int round = 1; round <= 4; round++) {
            CyclicBarrier ready = new CyclicBarrier(starters);
            CountDownLatch lost = new CountDownLatch(starters - 1);
            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            // The winner answers once the others have lost, so none can come after it.
            ScriptedReply answer = (request, onDelta) -> {
                requests.add(request);
                try {
                    lost.await();
                } catch (InterruptedException e) {
                    throw new ModelException("interrupted", false, e);
                }
                return ScriptedReply.text(ANSWER).respond(request, onDelta);
            };
            Agent<String> agent = Agent.builder("crash-test")
                    .model(ScriptedModel.byTurn(answer, answer, answer, answer))
                    .store(store).build();
            List<Object> outcomes = new CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < starters; i++) {
                threads.add(Thread.ofVirtual().start(() -> {
                    try {
                        ready.await();
                        outcomes.add(agent.run("Go", OWNER.withConversation(conversation)));
                    } catch (ConflictException e) {
                        outcomes.add(e);
                        lost.countDown();
                    } catch (Exception e) {
                        outcomes.add(e);
                    }
                }));
            }
            for (Thread thread : threads) {
                thread.join();
            }
            assertEquals(1, outcomes.stream()
                    .filter(RunResult.Completed.class::isInstance).count(), outcomes::toString);
            assertEquals(starters - 1, outcomes.stream()
                    .filter(ConflictException.class::isInstance).count(), outcomes::toString);
            assertEquals(1, requests.size());
            assertEquals(round * 2 - 1, requests.getFirst().messages().size(),
                    "only the winners' turns");
        }
        assertEquals(4, startedTurns(store, conversation));
    }

    /**
     * Deletes a conversation whose turns called another agent, and stops at every write in turn.
     * The conversation can't go on after that, and deleting it again deletes the rest.
     */
    @Test
    void deletesAConversationAlthoughDeletingStops() {
        RunStore store = store();
        try {
            store.delete(RunId.random());
        } catch (UnsupportedOperationException e) {
            abort("The store doesn't delete runs");
        }
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(ScriptedReply.text("Helped"))).build();
        Agent<String> agent = Agent.builder("deleter")
                .model(ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(ScriptedReply.toolCall(
                                "1", "helper", "{\"input\":\"Help\"}")),
                        ScriptedReply.text(ANSWER),
                        ScriptedReply.toolCalls(ScriptedReply.toolCall(
                                "2", "helper", "{\"input\":\"Help\"}")),
                        ScriptedReply.text(ANSWER)))
                .tools(helper.asTool("Helps")).store(store).build();
        for (int stopAt = 0; ; stopAt++) {
            ConversationId conversation = ConversationId.random();
            RunOptions options = OWNER.withConversation(conversation);
            agent.run("a", options);
            agent.run("b", options);
            List<RunId> deleted = new ArrayList<>();
            boolean stopped = false;
            try {
                new Conversations(new StoppingStore(store, stopAt))
                        .delete(conversation, deleted::add);
            } catch (CrashingStore.Crash e) {
                stopped = true;
                String at = "stopped at write " + stopAt;
                if (stopAt > 0) {
                    assertThrows(MissingTurnException.class, () -> agent.run("c", options), at);
                }
                new Conversations(store).delete(conversation, deleted::add);
            }
            assertEquals(4, Set.copyOf(deleted).size(), "each turn and the run it started");
            deleted.forEach(run -> assertFalse(store.exists(run)));
            assertTrue(new Conversations(store).read(conversation).isEmpty());
            if (!stopped) {
                assertEquals(6, stopAt, "a marker, four runs and the list of turns");
                break;
            }
        }
    }

    /**
     * Deletes a run and a conversation that called another agent and saved large results, and stops
     * at every write in turn, in the run store and in the content store. Whatever content is left
     * can still be found, and two processes that then delete at once leave nothing.
     */
    @Test
    @Timeout(180)
    void retentionLeavesNothingAlthoughDeletingStops() throws Exception {
        RunStore inner = store();
        ContentStore innerContents = contentStore();
        try {
            inner.delete(RunId.random());
            inner.listByLastEntry("run_finished", Instant.EPOCH, null, 1);
        } catch (UnsupportedOperationException e) {
            abort("The store doesn't delete or list runs");
        }
        for (int stopAt = 0; ; stopAt++) {
            String at = "stopped at write " + stopAt;
            String marker = "marker-" + RunId.random();
            Written written = new Written(inner, innerContents);
            ConversationId conversation = ConversationId.random();
            Agent<String> agent = markingAgent(written, marker, false);
            agent.run(marker, OWNER);
            agent.run(marker, OWNER.withConversation(conversation));
            agent.run(marker, OWNER.withConversation(conversation));
            Set<RunId> old = Set.copyOf(written.journals);
            assertEquals(7, old.size(), "three runs, those they started and a list of turns");
            assertEquals(6, written.contents.size());
            assertTrue(written.isLeft(marker, old));
            Agent<String> pausing = markingAgent(written, marker, true);
            RunId paused = pausing.run(marker, OWNER).run();
            Set<RunId> kept = new HashSet<>(written.journals);
            kept.removeAll(old);
            Instant before = Instant.now().plusSeconds(1);

            StoppingStore stopping = new StoppingStore(inner, stopAt);
            boolean stopped = false;
            try {
                RetentionReport dry = new Retention(inner).withContent(innerContents).dryRun()
                        .deleteFinishedBefore(before);
                assertTrue(written.journals.stream().allMatch(inner::exists), "a dry run");
                RetentionReport report = new Retention(stopping)
                        .withContent(stopping.stopping(innerContents)).deleteFinishedBefore(before);
                assertEquals(dry.runs(), report.runs());
                assertEquals(dry.conversations(), report.conversations());
            } catch (CrashingStore.Crash e) {
                stopped = true;
                for (Map.Entry<ContentRef, RunId> content : written.contents.entrySet()) {
                    assertTrue(inner.exists(content.getValue())
                            || !written.hasContent(content.getKey(), content.getValue()),
                            at + ": nothing can find this content");
                }
                deleteTwiceAtOnce(new Retention(inner).withContent(innerContents), before);
            }

            assertFalse(written.isLeft(marker, old), at);
            old.forEach(run -> assertFalse(inner.exists(run), at));
            assertTrue(kept.stream().allMatch(inner::exists), at);
            assertEquals(KeptReason.NOT_FINISHED, new Retention(inner).withContent(innerContents)
                    .deleteRun(paused).kept().keySet().iterator().next(), at);
            RunResult<String> waiting = pausing.resume(paused);
            RunResult<String> result = pausing.resume(paused, List.of(
                    ((RunResult.AwaitingDecision<String>) waiting).pending().getFirst()
                            .approve("ana")));
            assertEquals(ANSWER, ((RunResult.Completed<String>) result).output(), at);
            new Retention(inner).withContent(innerContents).deleteRun(paused);
            assertFalse(written.isLeft(marker, written.journals), at);
            if (!stopped) {
                assertTrue(stopAt > 14, at);
                break;
            }
        }
    }

    private static void deleteTwiceAtOnce(Retention retention, Instant before) throws Exception {
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    retention.deleteFinishedBefore(before);
                } catch (Throwable e) {
                    failures.add(e);
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(List.of(), failures);
    }

    /** Calls a helper, which saves a large result as this agent does, and answers. */
    private static Agent<String> markingAgent(Written stores, String marker, boolean approval) {
        Effects effects = new Effects();
        Tool large = Tools.of("large", "Returns much", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> (marker + " ").repeat(200));
        ContextPolicy policy = ContextPolicy.defaults().withResultSize(2048, 512);
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(
                                ScriptedReply.toolCall("h", "large", "{\"id\":\"1\"}")),
                        ScriptedReply.text(marker)))
                .tools(large).contentStore(stores).contextPolicy(policy).build();
        ScriptedReply work = ScriptedReply.toolCalls(
                ScriptedReply.toolCall("a", "large", "{\"id\":\"1\"}"),
                ScriptedReply.toolCall("b", "helper", "{\"input\":\"" + marker + "\"}"),
                ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}"));
        ScriptedReply answer = ScriptedReply.text(ANSWER);
        AgentBuilder<String> agent = Agent.builder("marker")
                .model(ScriptedModel.byTurn(work, answer, work, answer))
                .tools(large, helper.asTool("Helps"), effects.tool("send", ToolEffect.SIDE_EFFECT))
                .contentStore(stores).contextPolicy(policy).store(stores.runs());
        return (approval ? agent.requireApproval("send") : agent).build();
    }

    /** Remembers which journals and contents were written. */
    private static final class Written implements ContentStore {

        private final RunStore inner;
        private final ContentStore innerContents;
        private final Set<RunId> journals = ConcurrentHashMap.newKeySet();
        private final Map<ContentRef, RunId> contents = new java.util.IdentityHashMap<>();

        Written(RunStore inner, ContentStore innerContents) {
            this.inner = inner;
            this.innerContents = innerContents;
        }

        RunStore runs() {
            return new RunStore() {
                @Override
                public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                    journals.add(run);
                    inner.append(run, expectedSequence, entries);
                }

                @Override
                public List<JournalEntry> read(RunId run) {
                    return inner.read(run);
                }
            };
        }

        @Override
        public synchronized void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
            contents.put(ref, run);
            innerContents.saveBytes(run, ref, utf8);
        }

        @Override
        public Optional<StoredBytes> readBytes(RunId run, ContentRef ref, long offset, int length) {
            return innerContents.readBytes(run, ref, offset, length);
        }

        @Override
        public void delete(RunId run) {
            innerContents.delete(run);
        }

        boolean hasContent(ContentRef ref, RunId run) {
            return innerContents.readBytes(run, ref, 0, 1).isPresent();
        }

        /** Whether the text is anywhere in the journals or the content of these runs. */
        boolean isLeft(String text, Set<RunId> runs) {
            return runs.stream().anyMatch(run -> inner.read(run).toString().contains(text))
                    || contents.entrySet().stream().anyMatch(content ->
                            runs.contains(content.getValue())
                                    && hasContent(content.getKey(), content.getValue()));
        }
    }

    /** Stops, as if its process had died, before the write with this number. */
    private static final class StoppingStore implements RunStore {

        private final RunStore inner;
        private int left;
        private boolean probed;

        StoppingStore(RunStore inner, int left) {
            this.inner = inner;
            this.left = left;
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            count();
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public void delete(RunId run) {
            // The first only finds out whether the store can delete.
            if (probed) {
                count();
            }
            probed = true;
            inner.delete(run);
        }

        @Override
        public boolean deleteIfLast(RunId run, JournalEntry last) {
            count();
            return inner.deleteIfLast(run, last);
        }

        @Override
        public List<JournalEnd> listByLastEntry(
                String type, Instant before, JournalEnd after, int limit) {
            return inner.listByLastEntry(type, before, after, limit);
        }

        /** Its deletions are counted with those of this store. */
        ContentStore stopping(ContentStore contents) {
            return new ContentStore() {
                @Override
                public void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
                    throw new AssertionError("A deletion saves nothing");
                }

                @Override
                public Optional<StoredBytes> readBytes(
                        RunId run, ContentRef ref, long offset, int length) {
                    return contents.readBytes(run, ref, offset, length);
                }

                @Override
                public void delete(RunId run) {
                    count();
                    contents.delete(run);
                }
            };
        }

        private void count() {
            if (left-- <= 0) {
                throw new CrashingStore.Crash();
            }
        }
    }

    private static final int ROUNDS = 2;

    /** The state of the graph in the crash tests. */
    record Job(String id, int rounds) {}

    /** @param unknownOutcomes how often a person was asked whether a step had taken effect */
    private record GraphOutcome(RunResult.Completed<Job> result, int unknownOutcomes) {}

    /** Runs the graph to completion, restarting the "process" after a crash. */
    private static GraphOutcome driveGraph(
            GraphScenario scenario, CrashingStore store, Effects effects)
            throws InterruptedException {
        RunId run = null;
        int unknown = 0;
        for (int restarts = 0; restarts < 3; restarts++) {
            try {
                Graph<Job> graph = scenario.graph(store.process(), effects);
                RunResult<Job> result = run == null
                        ? graph.run(new Job("1", 0), OWNER)
                        : graph.resume(run, List.of(), APPROVER);
                while (result instanceof RunResult.AwaitingDecision<Job> waiting) {
                    List<Decision> decisions = new ArrayList<>();
                    for (PendingDecision pending : waiting.pending()) {
                        if (pending.reason() == PendingDecision.Reason.OUTCOME_UNKNOWN) {
                            unknown++;
                            decisions.add(pending.reject("tester", "it may have been sent"));
                        } else {
                            decisions.add(pending.approve("tester"));
                        }
                    }
                    result = graph.resume(waiting.run(), decisions, APPROVER);
                }
                return new GraphOutcome((RunResult.Completed<Job>) result, unknown);
            } catch (CrashingStore.Crash crash) {
                effects.awaitSteps(store, scenario.quietSteps());
                store.restart();
                run = store.firstRun();
            }
        }
        throw new AssertionError("The run did not complete after a crash");
    }

    /** The graphs that the crash tests run. */
    enum GraphScenario {
        /** Sending is a step of the graph that needs approval. */
        STEPS,
        /** Sending is a tool of an agent that needs approval, so the agent's run pauses. */
        AGENT,
        /** Sending takes effect but its answer is lost, so the graph asks a person. */
        LOST_ANSWER;

        /** Steps that have no effect themselves. */
        Set<String> quietSteps() {
            return this == AGENT
                    ? Set.of("fanout", "check", "send")
                    : Set.of("fanout", "check");
        }

        /**
         * Prepares, then looks up and sends at the same time, then checks in a loop. Only the
         * sending branch needs approval.
         */
        Graph<Job> graph(RunStore store, Effects effects) {
            GraphBuilder<Job> builder = Graph.builder("crash-test", Job.class)
                    .step("prepare", ToolEffect.IDEMPOTENT, (job, context) -> {
                        effects.record("upsert", context);
                        return job;
                    })
                    .parallel("fanout", (before, branches) -> before, "lookup", "send")
                    .step("lookup", ToolEffect.READ_ONLY, (job, context) -> {
                        effects.record("lookup", context);
                        return job;
                    })
                    .step("check", ToolEffect.READ_ONLY,
                            job -> new Job(job.id(), job.rounds() + 1))
                    .start("prepare")
                    .edge("prepare", "fanout")
                    .edge("lookup", Graph.END)
                    .edge("send", Graph.END)
                    .edge("fanout", "check")
                    .route("check", job -> job.rounds() < ROUNDS ? "check" : Graph.END,
                            "check", Graph.END)
                    .maxSteps(20)
                    .store(store);
            if (this == STEPS) {
                builder.step("send", ToolEffect.SIDE_EFFECT, (job, context) -> {
                    effects.record("send", context);
                    return job;
                }).requireApproval("send");
            } else if (this == LOST_ANSWER) {
                builder.step("send", ToolEffect.SIDE_EFFECT, (job, context) -> {
                    effects.record("send", context);
                    throw new OutcomeUnknownException("The answer was lost", null);
                });
            } else {
                Agent<String> sender = Agent.builder("sender")
                        .model(ScriptedModel.byTurn(
                                ScriptedReply.toolCalls(
                                        ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}")),
                                ScriptedReply.text(ANSWER)))
                        .tools(effects.tool("send", ToolEffect.SIDE_EFFECT))
                        .requireApproval("send")
                        .build();
                builder.agent("send", sender, Job::id, (job, answer) -> job);
            }
            return builder.build();
        }
    }

    /** @param unknownOutcomes how often a person was asked whether a tool had taken effect */
    private record Outcome(RunResult.Completed<String> result, int unknownOutcomes) {}

    /** Runs to completion, restarting the "process" after a crash and making decisions. */
    private static Outcome drive(Scenario scenario, CrashingStore store, Effects effects)
            throws InterruptedException {
        return drive(process -> scenario.agent(process, effects), store, effects);
    }

    private static Outcome drive(
            Function<RunStore, Agent<String>> process, CrashingStore store, Effects effects)
            throws InterruptedException {
        RunId run = null;
        int unknown = 0;
        for (int restarts = 0; restarts < 3; restarts++) {
            try {
                Agent<String> agent = process.apply(store.process());
                RunResult<String> result = run == null
                        ? agent.run("Go", OWNER)
                        : agent.resume(run, List.of(), APPROVER);
                while (result instanceof RunResult.AwaitingDecision<String> waiting) {
                    List<Decision> decisions = new ArrayList<>();
                    for (PendingDecision pending : waiting.pending()) {
                        if (pending.reason() == PendingDecision.Reason.OUTCOME_UNKNOWN) {
                            assertTrue(wasStarted(store, pending.callId()),
                                    pending + " never started, so its outcome is known");
                            unknown += Set.of("send", "publish").contains(pending.toolName())
                                    ? 1 : 0;
                            decisions.add(pending.reject("tester", "it may have been sent"));
                        } else {
                            decisions.add(pending.approve("tester"));
                        }
                    }
                    result = agent.resume(waiting.run(), decisions, APPROVER);
                }
                return new Outcome((RunResult.Completed<String>) result, unknown);
            } catch (CrashingStore.Crash crash) {
                effects.awaitTools(store);
                store.restart();
                run = store.firstRun();
            }
        }
        throw new AssertionError("The run did not complete after a crash");
    }

    /** Whether the journal of the call's run says that the call started. */
    private static boolean wasStarted(RunStore store, String callId) {
        RunId run = new RunId(callId.substring(0, callId.lastIndexOf('/')));
        return store.read(run).stream()
                .filter(entry -> entry.type().equals("tool_started")
                        || entry.type().equals("step_started"))
                .anyMatch(entry -> Effects.data(entry).path("callId").asText().equals(callId));
    }

    /** The agents that the crash tests run. */
    enum Scenario {
        /** Read-only, idempotent and side-effect tools run together. */
        PARALLEL_TOOLS,
        /** As above, but sending needs approval, so the run pauses and resumes. */
        WITH_APPROVAL,
        /**
         * As above, but upserting needs approval too, the first model always fails over to a
         * second, and each segment has a trace, so that every kind of grouped append happens.
         */
        GROUPED_APPENDS,
        /**
         * Another agent, used as a tool, upserts and sends, and sending needs approval. The
         * nested run pauses, and the calling run pauses with it.
         */
        NESTED,
        /**
         * A graph, used as a tool, upserts and then sends, and sending needs approval. The
         * graph's run pauses, and the calling run pauses with it.
         */
        NESTED_GRAPH,
        /**
         * Sending takes effect but doesn't return in time, so the run asks a person what
         * happened without a crash.
         */
        TIMED_OUT,
        /**
         * A side-effect tool fails and its circuit breaker opens, so the next call to it is
         * refused. That call never started, so nobody may be asked about it.
         */
        BREAKER_OPEN;

        Agent<String> agent(RunStore store, Effects effects) {
            return switch (this) {
                case GROUPED_APPENDS -> groupedAgent(store, effects);
                case NESTED -> nestedAgent(store, effects);
                case NESTED_GRAPH -> nestedGraphAgent(store, effects);
                case TIMED_OUT -> timedOutAgent(store, effects);
                case BREAKER_OPEN -> breakerAgent(store, effects);
                default -> RunStoreContract.agent(store, effects, this == WITH_APPROVAL);
            };
        }

        /** What the finished model calls used, however often the run was resumed. */
        Usage usage() {
            return switch (this) {
                case NESTED -> CACHED.plus(CACHED).plus(CACHED).plus(CACHED);
                case BREAKER_OPEN -> CACHED.plus(CACHED).plus(CACHED);
                default -> CACHED.plus(CACHED);
            };
        }
    }

    /** What each model call in the crash tests uses. */
    private static final Usage CACHED = new Usage(100, 5, 60, 30);

    /** The name of the agent that the nested scenario uses as a tool. */
    private static final String WORKER = "worker";
    /** The tools that don't count their calls. */
    private static final Set<String> QUIET_TOOLS = Set.of(WORKER, ContextPolicy.READ_RESULT);

    private static Agent<String> nestedAgent(RunStore store, Effects effects) {
        Agent<String> worker = Agent.builder(WORKER)
                .model(ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(
                                ScriptedReply.toolCall("c", "upsert", "{\"id\":\"1\"}"),
                                ScriptedReply.toolCall("d", "send", "{\"id\":\"1\"}"))
                                .withUsage(CACHED),
                        ScriptedReply.text("Worker done").withUsage(CACHED)))
                .tools(effects.tool("upsert", ToolEffect.IDEMPOTENT),
                        effects.tool("send", ToolEffect.SIDE_EFFECT))
                .requireApproval("send")
                .store(store)
                .build();
        return Agent.builder("crash-test")
                .model(ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(
                                ScriptedReply.toolCall("a", "lookup", "{\"id\":\"1\"}"),
                                ScriptedReply.toolCall("b", WORKER, "{\"input\":\"Go\"}"))
                                .withUsage(CACHED),
                        ScriptedReply.text(ANSWER).withUsage(CACHED)))
                .tools(effects.tool("lookup", ToolEffect.READ_ONLY), worker.asTool("Does the work"))
                .store(store)
                .build();
    }

    private static Agent<String> nestedGraphAgent(RunStore store, Effects effects) {
        Graph<Item> worker = Graph.builder(WORKER, Item.class)
                .step("upsert", ToolEffect.IDEMPOTENT, (item, context) -> {
                    effects.record("upsert", context);
                    return item;
                })
                .step("send", ToolEffect.SIDE_EFFECT, (item, context) -> {
                    effects.record("send", context);
                    return item;
                })
                .start("upsert")
                .edge("upsert", "send")
                .edge("send", Graph.END)
                .requireApproval("send")
                .store(store)
                .build();
        return Agent.builder("crash-test")
                .model(ScriptedModel.byTurn(
                        ScriptedReply.toolCalls(
                                ScriptedReply.toolCall("a", "lookup", "{\"id\":\"1\"}"),
                                ScriptedReply.toolCall("b", WORKER, "{\"id\":\"1\"}"))
                                .withUsage(CACHED),
                        ScriptedReply.text(ANSWER).withUsage(CACHED)))
                .tools(effects.tool("lookup", ToolEffect.READ_ONLY), worker.asTool("Does the work"))
                .store(store)
                .build();
    }

    private static Agent<String> timedOutAgent(RunStore store, Effects effects) {
        Tool send = Tools.of("send", "Does send", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    effects.record("send", context);
                    new CountDownLatch(1).await();
                    return "never";
                });
        return Agent.builder("crash-test")
                .model(toolsThenAnswer())
                .tools(effects.tool("lookup", ToolEffect.READ_ONLY),
                        effects.tool("upsert", ToolEffect.IDEMPOTENT), send)
                .toolPolicy("send", ToolPolicy.none().withTimeout(Duration.ofMillis(50)))
                .store(store)
                .build();
    }

    private static Agent<String> breakerAgent(RunStore store, Effects effects) {
        Tool broken = Tools.of("broken", "Always fails", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    effects.record("broken", context);
                    throw new IllegalStateException("broken");
                });
        ScriptedModel model = ScriptedModel.byTurn(
                ScriptedReply.toolCalls(ScriptedReply.toolCall("x", "broken", "{\"id\":\"1\"}"))
                        .withUsage(CACHED),
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("a", "lookup", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("b", "upsert", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("d", "broken", "{\"id\":\"1\"}"))
                        .withUsage(CACHED),
                ScriptedReply.text(ANSWER).withUsage(CACHED));
        return agentBuilder(store, effects, model)
                .tools(broken)
                .toolPolicy("broken", ToolPolicy.none()
                        .withCircuitBreaker(1, Duration.ofHours(1)))
                .build();
    }

    private static Agent<String> groupedAgent(RunStore store, Effects effects) {
        ChatModel broken = ScriptedModel.byTurn(
                ScriptedReply.failure(true), ScriptedReply.failure(true));
        RunObservation traced = new RunObservation() {
            @Override
            public TraceRef trace() {
                return new TraceRef("trace", "span");
            }
        };
        return agentBuilder(store, effects, FallbackModel.of(broken, toolsThenAnswer()))
                .requireApproval("upsert", "send")
                .observer(segment -> traced)
                .build();
    }

    private static Agent<String> approvalAgent(RunStore store, Effects effects) {
        return agent(store, effects, true);
    }

    record Item(String id) {}

    private static Agent<String> agent(RunStore store, Effects effects, boolean approval) {
        AgentBuilder<String> builder = agentBuilder(store, effects, toolsThenAnswer());
        if (approval) {
            builder.requireApproval("send");
        }
        return builder.build();
    }

    private static ScriptedModel toolsThenAnswer() {
        return ScriptedModel.byTurn(
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("a", "lookup", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("b", "upsert", "{\"id\":\"1\"}"),
                        ScriptedReply.toolCall("c", "send", "{\"id\":\"1\"}"))
                        .withUsage(CACHED),
                ScriptedReply.text(ANSWER).withUsage(CACHED));
    }

    private static AgentBuilder<String> agentBuilder(
            RunStore store, Effects effects, ChatModel model) {
        return Agent.builder("crash-test")
                .model(model)
                .tools(effects.tool("lookup", ToolEffect.READ_ONLY),
                        effects.tool("upsert", ToolEffect.IDEMPOTENT),
                        effects.tool("send", ToolEffect.SIDE_EFFECT))
                .store(store);
    }

    /** Counts what the tools did. */
    static final class Effects {

        private final Map<String, List<String>> calls = new ConcurrentHashMap<>();
        private final Set<String> workedFor = ConcurrentHashMap.newKeySet();
        private final AtomicInteger counted = new AtomicInteger();
        private final AtomicInteger unknownOutcomes = new AtomicInteger();

        Tool tool(String name, ToolEffect effect) {
            return Tools.of(name, "Does " + name, Item.class, effect, (item, context) -> {
                record(name, context);
                return name + " ok";
            });
        }

        /** As above, but its result says which step it did, and is long. */
        Tool step(String name, ToolEffect effect) {
            return Tools.of(name, "Does " + name, Item.class, effect, (item, context) -> {
                record(name, context);
                return "Step " + item.id() + " ok" + ".".repeat(800);
            });
        }

        /** As above, but its result is too large to send. */
        Tool large(String name, ToolEffect effect) {
            return Tools.of(name, "Does " + name, Item.class, effect, (item, context) -> {
                record(name, context);
                return (name + " ok ").repeat(LARGE).substring(0, LARGE);
            });
        }

        int count(String tool) {
            return calls.getOrDefault(tool, List.of()).size();
        }

        Set<String> keys(String tool) {
            return Set.copyOf(calls.getOrDefault(tool, List.of()));
        }

        void record(String name, ToolContext context) {
            workedFor.add(context.user() + " at " + context.tenant());
            calls.computeIfAbsent(name, k -> new CopyOnWriteArrayList<>())
                    .add(context.idempotencyKey());
        }

        /** The users and tenants that the calls saw. */
        Set<String> workedFor() {
            return Set.copyOf(workedFor);
        }

        private int total() {
            return calls.values().stream().mapToInt(List::size).sum();
        }

        /**
         * Waits for the graph's steps and its agents' tools that started before the crash, as a
         * dying process would have run them.
         */
        void awaitSteps(CrashingStore store, Set<String> quiet) throws InterruptedException {
            RunId run = store.firstRun();
            long expected = run == null ? 0 : starts(store, run, quiet);
            JournalEntry crashed = store.crashedEntry();
            if (store.crashedAfterSaving() && crashed != null
                    && hasEffect(store, run, crashed, quiet)) {
                expected--;
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (total() < expected && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
        }

        /** Counts the starts of steps and tools that have an effect, in a run and its children. */
        private static long starts(RunStore store, RunId run, Set<String> quiet) {
            Map<String, String> nodes = new HashMap<>();
            long count = 0;
            for (JournalEntry entry : store.read(run)) {
                JsonNode data = data(entry);
                switch (entry.type()) {
                    case "step_requested" -> nodes.put(
                            data.path("callId").asText(), data.path("node").asText());
                    case "step_started" -> count += quiet.contains(
                            nodes.get(data.path("callId").asText())) ? 0 : 1;
                    case "tool_started" -> count++;
                    case "agent_called" -> count += starts(
                            store, new RunId(data.path("childRunId").asText()), quiet);
                    default -> { }
                }
            }
            return count;
        }

        private static boolean hasEffect(
                RunStore store, RunId run, JournalEntry crashed, Set<String> quiet) {
            if (crashed.type().equals("tool_started")) {
                return true;
            }
            if (!crashed.type().equals("step_started")) {
                return false;
            }
            String callId = data(crashed).path("callId").asText();
            return store.read(run).stream()
                    .filter(entry -> entry.type().equals("step_requested"))
                    .map(Effects::data)
                    .filter(data -> data.path("callId").asText().equals(callId))
                    .noneMatch(data -> quiet.contains(data.path("node").asText()));
        }

        private static JsonNode data(JournalEntry entry) {
            try {
                return JSON.readTree(entry.dataJson());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * Waits for tools that started before the crash, as a dying process would have run
         * them. Each tool runs once for each start in the journal.
         */
        void awaitTools(CrashingStore store) throws InterruptedException {
            RunId run = store.firstRun();
            long starts = run == null ? 0 : toolStarts(store, run);
            boolean savedButNotRun = store.crashedBeforeToolRan()
                    && !QUIET_TOOLS.contains(toolName(store, store.crashedEntry()))
                    // A step of a graph used as a tool.
                    || store.crashedAfterSaving()
                    && store.crashedEntry().type().equals("step_started");
            long expected = starts - (savedButNotRun ? 1 : 0);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (total() < expected && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
        }
    }

    /**
     * Counts the starts of tools that count their calls, in a run and the runs its calls
     * started. Those of {@link #QUIET_TOOLS} count nothing themselves.
     */
    private static long toolStarts(RunStore store, RunId run) {
        Map<String, String> names = new HashMap<>();
        long count = 0;
        for (JournalEntry entry : store.read(run)) {
            JsonNode data = Effects.data(entry);
            String callId = data.path("callId").asText();
            switch (entry.type()) {
                case "tool_requested" -> names.put(callId, data.path("call").path("name").asText());
                case "tool_started" -> count += QUIET_TOOLS.contains(names.get(callId)) ? 0 : 1;
                // Every step of the graph used as a tool counts its calls.
                case "step_started" -> count++;
                case "agent_called" ->
                        count += toolStarts(store, new RunId(data.path("childRunId").asText()));
                default -> { }
            }
        }
        return count;
    }

    /** The tool that a tool start belongs to, found in the run of its call. */
    private static String toolName(RunStore store, JournalEntry started) {
        String callId = Effects.data(started).path("callId").asText();
        RunId run = new RunId(callId.substring(0, callId.lastIndexOf('/')));
        return store.read(run).stream()
                .filter(entry -> entry.type().equals("tool_requested"))
                .map(Effects::data)
                .filter(data -> data.path("callId").asText().equals(callId))
                .map(data -> data.path("call").path("name").asText())
                .findFirst()
                .orElse(null);
    }

    private static JournalEntry entry(long sequence, String text) {
        return entry(sequence, "test", text);
    }

    private static JournalEntry entry(long sequence, String type, String text) {
        return new JournalEntry(sequence, Instant.parse("2026-12-15T10:00:00Z").plusMillis(sequence),
                1, type, "{\"text\":\"" + text + "\"}");
    }
}
