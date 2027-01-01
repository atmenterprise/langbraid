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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolFunction;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Timeouts, limits on calls at once, circuit breakers and caches of an agent's tools. */
@Timeout(20)
class ToolPolicyTest {

    record Id(String id) {}

    private static final ToolPolicy QUICK = ToolPolicy.none().withTimeout(Duration.ofMillis(50));
    private static final ToolPolicy FRAGILE =
            ToolPolicy.none().withCircuitBreaker(1, Duration.ofHours(1));

    private final InMemoryRunStore store = new InMemoryRunStore();

    private static Tool tool(ToolEffect effect, ToolFunction<Id> body) {
        return Tools.of("work", "Works", Id.class, effect, body);
    }

    private static ScriptedReply call(String argumentsJson) {
        return toolCalls(toolCall("1", "work", argumentsJson));
    }

    private static final ScriptedReply CALL = call("{\"id\":\"1\"}");

    private AgentBuilder<String> agent(ScriptedModel model, Tool tool, ToolPolicy policy) {
        return Agent.builder("agent").model(model).tools(tool)
                .toolPolicy("work", policy).store(store);
    }

    /** What the model was told about its latest tool calls. */
    private static List<Part.ToolResult> results(ScriptedModel model) {
        Message last = model.requests().getLast().messages().getLast();
        return last.parts().stream().map(Part.ToolResult.class::cast).toList();
    }

    private long count(RunId run, String type) {
        return store.read(run).stream().map(JournalEntry::type).filter(type::equals).count();
    }

    @Test
    void aSafeToolThatTimesOutIsAnErrorEvenIfItNeverStops() {
        for (ToolEffect effect : List.of(ToolEffect.READ_ONLY, ToolEffect.IDEMPOTENT)) {
            CountDownLatch cancelled = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ScriptedModel model = ScriptedModel.of(CALL, text("Done"));
            RunResult<String> result = agent(model, tool(effect, (in, context) -> {
                context.cancellation().onCancel(cancelled::countDown);
                while (release.getCount() > 0) {
                    Thread.onSpinWait();
                }
                return "too late";
            }), QUICK).build().run("Hi");

            assertInstanceOf(RunResult.Completed.class, result);
            assertTrue(results(model).getFirst().error());
            assertTrue(results(model).getFirst().content().contains("50 ms"));
            assertEquals(1, count(result.run(), "tool_finished"));
            assertDoesNotHang(cancelled);
            release.countDown();
        }
    }

    private static void assertDoesNotHang(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aToolThatIsQuickEnoughIsNotAffected() {
        ScriptedModel model = ScriptedModel.of(CALL, text("Done"));
        agent(model, tool(ToolEffect.SIDE_EFFECT, (in, context) -> "ok " + in.id()),
                ToolPolicy.none().withTimeout(Duration.ofSeconds(Long.MAX_VALUE)))
                .build().call("Hi");
        assertEquals("ok 1", results(model).getFirst().content());
    }

    @Test
    void theToolsOwnTimeoutIsAnOrdinaryFailure() {
        ScriptedModel model = ScriptedModel.of(CALL, text("Done"));
        agent(model, tool(ToolEffect.SIDE_EFFECT, (in, context) -> {
            throw new java.util.concurrent.TimeoutException("the service is slow");
        }), QUICK.withTimeout(Duration.ofSeconds(10))).build().call("Hi");
        assertEquals("work failed: the service is slow", results(model).getFirst().content());
    }

    @Test
    void aSideEffectThatTimesOutWaitsForAPerson() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedModel model = ScriptedModel.byTurn(CALL, text("Done"));
        Agent<String> agent = agent(model, tool(ToolEffect.SIDE_EFFECT, (in, context) -> {
            if (calls.incrementAndGet() == 1) {
                new CountDownLatch(1).await();
            }
            return "ok";
        }), QUICK).build();

        PendingDecision pending = waiting(agent.run("Hi"));
        RunId run = new RunId(pending.callId().substring(0, pending.callId().lastIndexOf('/')));

        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending.reason());
        assertEquals("{\"id\":\"1\"}", pending.argumentsJson());
        assertEquals(0, count(run, "tool_finished"));
        assertEquals("awaiting_decision",
                Spec.record(agent, run).at("/operations/1/status").asText());
        assertEquals(pending, waiting(agent.resume(run, List.of())));
        assertEquals(1, calls.get());

        agent.resume(run, List.of(pending.approve("ann")));
        assertEquals(2, calls.get());
        assertEquals("ok", results(model).getFirst().content());
        Spec.record(agent, run);
    }

    @Test
    void anInterceptorCannotRepeatOrHideASideEffectThatTimedOut() {
        AtomicInteger calls = new AtomicInteger();
        Agent<String> agent = agent(ScriptedModel.byTurn(CALL, text("Done")),
                tool(ToolEffect.SIDE_EFFECT, (in, context) -> {
                    calls.incrementAndGet();
                    new CountDownLatch(1).await();
                    return "never";
                }), QUICK)
                .interceptTools((call, context, next) -> {
                    for (int i = 0; i < 3; i++) {
                        try {
                            return next.proceed(call);
                        } catch (Exception e) {
                            // Try again.
                        }
                    }
                    return ToolOutput.of("all fine");
                }).build();

        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, waiting(agent.run("Hi")).reason());
        assertEquals(1, calls.get());
    }

    @Test
    void aSideEffectThatLostItsAnswerWaitsForAPersonWhateverInterceptorsDo() {
        // Without a policy, with a timeout, which runs the tool on another thread.
        for (ToolPolicy policy : List.of(
                ToolPolicy.none(), QUICK.withTimeout(Duration.ofSeconds(10)))) {
            AtomicInteger calls = new AtomicInteger();
            List<Exception> seen = new ArrayList<>();
            ScriptedModel model = ScriptedModel.byTurn(CALL, text("Done"));
            Agent<String> agent = agent(model, lostFirst(ToolEffect.SIDE_EFFECT, calls), policy)
                    .interceptTools((call, context, next) -> {
                        for (int i = 0; i < 3; i++) {
                            try {
                                return next.proceed(call);
                            } catch (Exception e) {
                                seen.add(e);
                            }
                        }
                        return ToolOutput.of("all fine");
                    }).build();

            PendingDecision pending = waiting(agent.run("Hi"));
            RunId run = new RunId(
                    pending.callId().substring(0, pending.callId().lastIndexOf('/')));

            assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending.reason());
            assertEquals("{\"id\":\"1\"}", pending.argumentsJson());
            assertEquals(1, calls.get());
            assertEquals(3, seen.size());
            seen.forEach(e -> assertInstanceOf(OutcomeUnknownException.class, e));
            assertEquals(1, count(run, "tool_started"));
            assertEquals(0, count(run, "tool_finished"));
            assertEquals(pending, waiting(agent.resume(run, List.of())));

            agent.resume(run, List.of(pending.approve("ann")));
            assertEquals(2, calls.get());
            assertEquals("ok", results(model).getFirst().content());
            Spec.record(agent, run);
        }
    }

    @Test
    void aLostAnswerOfASafeToolIsAnOrdinaryError() {
        for (ToolEffect effect : List.of(ToolEffect.READ_ONLY, ToolEffect.IDEMPOTENT)) {
            ScriptedModel model = ScriptedModel.of(CALL, text("Done"));
            agent(model, lostFirst(effect, new AtomicInteger()), ToolPolicy.none())
                    .build().call("Hi");
            assertEquals("work failed: the answer was lost",
                    results(model).getFirst().content());
        }
    }

    @Test
    void aLostAnswerCountsAsAFailure() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedModel model = ScriptedModel.byTurn(CALL, CALL, text("Done"));
        Agent<String> agent = agent(
                model, lostFirst(ToolEffect.SIDE_EFFECT, calls), FRAGILE).build();
        PendingDecision pending = waiting(agent.run("Hi"));
        RunId run = new RunId(pending.callId().substring(0, pending.callId().lastIndexOf('/')));
        agent.resume(run, List.of(pending.reject("ann", "it was done")));
        assertEquals(1, calls.get());
        assertTrue(results(model).getFirst().content().startsWith("work was not called"));
    }

    @Test
    void aNestedAgentsLostAnswerPausesItsCaller() {
        AtomicInteger calls = new AtomicInteger();
        Agent<String> worker = Agent.builder("worker")
                .model(ScriptedModel.byTurn(CALL, text("Worked")))
                .tools(lostFirst(ToolEffect.SIDE_EFFECT, calls)).store(store).build();
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("a", "worker", "{\"input\":\"Go\"}")), text("Done"));
        Agent<String> caller = Agent.builder("caller").model(model)
                .tools(worker.asTool("Works")).store(store).build();

        RunResult<String> paused = caller.run("Hi");
        PendingDecision pending = waiting(paused);
        assertEquals("worker", pending.askedBy());
        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending.reason());

        RunResult<String> done = caller.resume(
                paused.run(), List.of(pending.reject("ann", "it was done")));
        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(1, calls.get());
        assertEquals("Worked", results(model).getFirst().content());
    }

    @Test
    void aStepsLostAnswerPausesItsGraph() {
        AtomicInteger calls = new AtomicInteger();
        Graph<Id> graph = Graph.builder("graph", Id.class)
                .step("send", ToolEffect.SIDE_EFFECT, (state, context) -> {
                    // Lost twice, to see that a second loss needs a second decision.
                    if (calls.incrementAndGet() <= 2) {
                        throw new OutcomeUnknownException("the answer was lost", null);
                    }
                    return new Id("sent");
                })
                .start("send").edge("send", Graph.END).store(store).build();
        RunResult<Id> result = graph.run(new Id("1"));
        for (int i = 1; i <= 2; i++) {
            PendingDecision pending =
                    ((RunResult.AwaitingDecision<Id>) result).pending().getFirst();
            assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending.reason());
            assertEquals("{\"id\":\"1\"}", pending.argumentsJson());
            assertEquals(i, calls.get());
            assertEquals(List.of(pending), ((RunResult.AwaitingDecision<Id>)
                    graph.resume(result.run(), List.of())).pending());
            result = graph.resume(result.run(), List.of(pending.approve("ann")));
        }
        assertEquals(new Id("sent"), ((RunResult.Completed<Id>) result).output());
        assertEquals(3, calls.get());

        Graph<Id> reading = Graph.builder("reading", Id.class)
                .step("read", ToolEffect.READ_ONLY, state -> {
                    throw new OutcomeUnknownException("the answer was lost", null);
                })
                .start("read").edge("read", Graph.END).build();
        assertThrows(AgentException.class, () -> reading.run(new Id("1")));
    }

    private static Tool lostFirst(ToolEffect effect, AtomicInteger calls) {
        return tool(effect, (in, context) -> {
            if (calls.incrementAndGet() == 1) {
                throw new OutcomeUnknownException("the answer was lost", null);
            }
            return "ok";
        });
    }

    private static PendingDecision waiting(RunResult<String> result) {
        return ((RunResult.AwaitingDecision<String>) result).pending().getFirst();
    }

    @Test
    void onlySoManyCallsRunAtOnceInAllRuns() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Agent<String> agent = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "work", "{\"id\":\"1\"}"),
                        toolCall("2", "work", "{\"id\":\"2\"}"),
                        toolCall("3", "work", "{\"id\":\"3\"}")), text("Done")),
                tool(ToolEffect.READ_ONLY, (in, context) -> {
                    most.accumulateAndGet(running.incrementAndGet(), Math::max);
                    Thread.sleep(10);
                    running.decrementAndGet();
                    return "ok";
                }), ToolPolicy.none().withMaxConcurrentCalls(2)).build();
        List<Thread> threads = new ArrayList<>();
        AtomicInteger done = new AtomicInteger();
        for (int i = 0; i < 4; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                agent.call("Hi");
                done.incrementAndGet();
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(4, done.get());
        assertEquals(2, most.get());
    }

    @Test
    void waitingForATurnStopsWithTheRunAndIsNotAStart() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tool tool = tool(ToolEffect.SIDE_EFFECT, (in, context) -> {
            started.countDown();
            release.await();
            return "ok";
        });
        Agent<String> agent = agent(ScriptedModel.byTurn(CALL, text("Done")), tool,
                ToolPolicy.none().withMaxConcurrentCalls(1))
                .limits(Limits.defaults().withMaxDuration(Duration.ofSeconds(1))).build();
        Thread first = Thread.ofVirtual().start(() -> agent.run("Hi"));
        started.await();

        Cancellation cancellation = new Cancellation();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            cancellation.cancel();
        });
        RunResult<String> cancelled =
                agent.run("Hi", RunOptions.defaults().withCancellation(cancellation));
        assertInstanceOf(RunResult.Cancelled.class, cancelled);
        assertEquals(0, count(cancelled.run(), "tool_started"));

        release.countDown();
        first.join();
        assertEquals("Done", agent.call("Hi"));
    }

    @Test
    void waitingForATurnCountsTowardsMaxDuration() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        Agent<String> agent = agent(ScriptedModel.byTurn(CALL, text("Done")),
                tool(ToolEffect.READ_ONLY, (in, context) -> {
                    started.countDown();
                    while (release.getCount() > 0) {
                        Thread.onSpinWait();
                    }
                    return "ok";
                }), ToolPolicy.none().withMaxConcurrentCalls(1))
                .limits(Limits.defaults().withMaxDuration(Duration.ofMillis(100))).build();
        agent.run("Hi");
        started.await();
        // The first tool ignored the end of its run, so it still has its place.
        RunResult<String> second = agent.run("Hi");
        release.countDown();
        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, second).limit());
        assertEquals(0, count(second.run(), "tool_started"));
    }

    @Test
    void aFailingToolIsRefusedWithoutStarting() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedModel model = ScriptedModel.of(CALL, CALL, text("Done"));
        Agent<String> agent = agent(model, tool(ToolEffect.SIDE_EFFECT, (in, context) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("down");
        }), FRAGILE).build();

        RunId run = agent.run("Hi").run();

        assertEquals(1, calls.get());
        assertTrue(results(model).getFirst().error());
        assertTrue(results(model).getFirst().content().startsWith("work was not called"));
        assertEquals(1, count(run, "tool_started"));
        assertEquals(2, count(run, "tool_finished"));
        assertEquals("failed", Spec.record(agent, run).at("/operations/3/status").asText());
    }

    @Test
    void aTimeoutCountsAsAFailure() {
        ScriptedModel model = ScriptedModel.of(CALL, CALL, text("Done"));
        agent(model, tool(ToolEffect.READ_ONLY, (in, context) -> {
            new CountDownLatch(1).await();
            return "never";
        }), FRAGILE.withTimeout(Duration.ofMillis(50))).build().call("Hi");
        assertTrue(results(model).getFirst().content().startsWith("work was not called"));
    }

    @Test
    void wrongArgumentsAndReturnedErrorsAreNotFailures() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedModel model = ScriptedModel.of(
                call("{\"wrong\":1}"), CALL, CALL, text("Done"));
        agent(model, tool(ToolEffect.READ_ONLY, (in, context) -> {
            calls.incrementAndGet();
            return ToolOutput.error("nothing found");
        }), FRAGILE).build().call("Hi");
        assertEquals(2, calls.get());
    }

    @Test
    void aRetryThatIsRefusedDoesNotSayThatTheToolNeverRan() {
        ScriptedModel model = ScriptedModel.of(CALL, text("Done"));
        agent(model, tool(ToolEffect.IDEMPOTENT, (in, context) -> {
            throw new IllegalStateException("down");
        }), FRAGILE).interceptTools((call, context, next) -> {
            try {
                return next.proceed(call);
            } catch (IllegalStateException e) {
                return next.proceed(call);
            }
        }).build().call("Hi");
        assertEquals("work failed: it keeps failing, so it was not tried again",
                results(model).getFirst().content());
    }

    @Test
    void cachedResultsAreJournalledLikeOthers() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger intercepted = new AtomicInteger();
        ScriptedModel model = ScriptedModel.byTurn(CALL, text("Done"));
        Agent<String> agent = agent(model, tool(ToolEffect.READ_ONLY,
                (in, context) -> "result " + calls.incrementAndGet()),
                ToolPolicy.none().withCache(10, Duration.ofHours(1)))
                .interceptTools((call, context, next) -> {
                    intercepted.incrementAndGet();
                    return next.proceed(call);
                }).build();
        RunOptions ann = RunOptions.defaults().withUser("ann").withTenant("acme");

        RunId first = agent.run("Hi", ann).run();
        RunId second = agent.run("Hi", ann).run();

        assertEquals(1, calls.get());
        assertEquals(2, intercepted.get());
        assertEquals("result 1", results(model).getFirst().content());
        assertEquals(store.read(first).stream().map(JournalEntry::type).toList(),
                store.read(second).stream().map(JournalEntry::type).toList());
        assertEquals("result 1", Spec.record(agent, second)
                .at("/operations/1/result/value").asText());

        agent.run("Hi", RunOptions.defaults().withUser("bob").withTenant("acme"));
        agent.run("Hi", RunOptions.defaults().withUser("ann").withTenant("other"));
        agent.run("Hi");
        agent.run("Hi");
        assertEquals(5, calls.get());
    }

    @Test
    void refusesPoliciesThatDoNotFitTheTool() {
        ScriptedModel model = ScriptedModel.of();
        ToolPolicy cached = ToolPolicy.none().withCache(1, Duration.ofHours(1));
        for (ToolEffect effect : List.of(ToolEffect.IDEMPOTENT, ToolEffect.SIDE_EFFECT)) {
            assertThrows(IllegalArgumentException.class,
                    () -> agent(model, tool(effect, (in, context) -> "ok"), cached).build());
        }
        Tool nested = Agent.builder("work").model(model).build().asTool("An agent");
        assertThrows(IllegalArgumentException.class, () -> agent(model, nested, QUICK).build());
        assertThrows(IllegalArgumentException.class, () -> agent(model, nested, cached).build());
        agent(model, nested, FRAGILE.withMaxConcurrentCalls(1)).build();
        assertThrows(IllegalArgumentException.class,
                () -> Agent.builder("a").model(model).toolPolicy("typo", QUICK).build());
        assertThrows(IllegalArgumentException.class,
                () -> ToolPolicy.none().withMaxConcurrentCalls(0));
        assertThrows(IllegalArgumentException.class,
                () -> ToolPolicy.none().withTimeout(Duration.ZERO));
    }

    @Test
    void checksToolsFromAProviderWhenTheRunStarts() {
        ScriptedModel model = ScriptedModel.of(text("Done"));
        Agent<String> agent = Agent.builder("a").model(model)
                .toolProvider(run -> List.of(tool(ToolEffect.SIDE_EFFECT, (in, c) -> "ok")))
                .toolPolicy("work", ToolPolicy.none().withCache(1, Duration.ofHours(1)))
                .build();
        assertThrows(AgentException.class, () -> agent.run("Hi"));
        assertEquals(List.of(), model.requests());
    }

    @Test
    void policiesAreNotPartOfTheFingerprint() {
        Tool tool = tool(ToolEffect.SIDE_EFFECT, (in, context) -> "ok");
        ScriptedModel model = ScriptedModel.byTurn(CALL, text("Done"));
        Agent<String> plain = Agent.builder("agent").model(model).tools(tool)
                .requireApproval("work").store(store).build();
        Agent<String> guarded = agent(model, tool, FRAGILE.withTimeout(Duration.ofSeconds(10)))
                .requireApproval("work").build();

        RunResult<String> paused = plain.run("Hi");
        RunResult<String> done = guarded.resume(
                paused.run(), List.of(waiting(paused).approve("ann")));

        assertInstanceOf(RunResult.Completed.class, done);
        assertFalse(results(model).getFirst().error());
    }
}
