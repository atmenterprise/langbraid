// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.hang;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.IncompleteRunException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolFunction;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Cancellation and every limit. */
@Timeout(10)
class StoppingTest {

    record Empty() {}

    private static final ScriptedReply CALL_WAIT = toolCalls(toolCall("1", "wait", "{}"));

    @Test
    void cancellingInterruptsTheModel() {
        Cancellation cancellation = new Cancellation();
        Agent<String> agent = Agent.builder("agent").model(ScriptedModel.of(hang())).build();

        RunResult<String> result = agent.run("Hi", RunOptions.defaults()
                .withCancellation(cancellation)
                .withEvents(event -> cancelSoon(cancellation)));

        assertInstanceOf(RunResult.Cancelled.class, result);
        JsonNode record = Spec.record(agent, result.run());
        assertEquals("cancelled", record.at("/run/status").asText());
        assertEquals("cancelled", record.at("/operations/0/status").asText());
        assertEquals("cancelled", record.at("/operations/0/attempts/0/outcome").asText());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void cancellingDoesNotWaitForAToolThatIgnoresIt() throws InterruptedException {
        Cancellation cancellation = new Cancellation();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        Events events = new Events();
        Agent<String> agent = agent(Limits.defaults(), (in, ctx) -> {
            cancellation.cancel();
            while (release.getCount() > 0) {
                Thread.onSpinWait();
            }
            ended.countDown();
            return "too late";
        }, CALL_WAIT);

        RunResult<String> result = agent.run("Hi",
                RunOptions.defaults().withCancellation(cancellation).withEvents(events));
        JsonNode before = Spec.record(agent, result.run());
        release.countDown();
        ended.await();
        Thread.sleep(50);

        assertInstanceOf(RunResult.Cancelled.class, result);
        assertEquals("interrupted", before.at("/operations/1/status").asText());
        assertEquals(before, Spec.record(agent, result.run()));
        assertEquals("finished CANCELLED", events.summary().getLast());
    }

    @Test
    void cancellingBeforeTheRunMakesNoCalls() {
        Cancellation cancellation = new Cancellation();
        cancellation.cancel();
        ScriptedModel model = ScriptedModel.of(text("Hello"));

        RunResult<String> result = Agent.builder("agent").model(model).build()
                .run("Hi", RunOptions.defaults().withCancellation(cancellation));

        assertInstanceOf(RunResult.Cancelled.class, result);
        assertEquals(List.of(), model.requests());
    }

    @Test
    void interruptingTheCallingThreadStopsToolsAndKeepsTheInterrupt() {
        Thread caller = Thread.currentThread();
        AtomicReference<Cancellation> seen = new AtomicReference<>();
        Agent<String> agent = agent(Limits.defaults(), (in, ctx) -> {
            seen.set(ctx.cancellation());
            caller.interrupt();
            new CountDownLatch(1).await();
            return "never";
        }, CALL_WAIT);

        RunResult<String> result = agent.run("Hi");

        assertTrue(Thread.interrupted());
        assertInstanceOf(RunResult.Cancelled.class, result);
        assertTrue(seen.get().isCancelled());
    }

    @Test
    void stopsAfterTooManyModelCalls() {
        Agent<String> agent = agent(Limits.defaults().withMaxModelCalls(2),
                (in, ctx) -> "ok", CALL_WAIT, CALL_WAIT, CALL_WAIT);
        assertLimit(agent, Limit.MODEL_CALLS, 2, 2);
    }

    @Test
    void retriesCountAsModelCalls() {
        ScriptedModel model = ScriptedModel.of(failure(true), failure(true), failure(true));
        Agent<String> agent = Agent.builder("agent").model(model)
                .retryPolicy(new RetryPolicy(3, Duration.ZERO))
                .limits(Limits.defaults().withMaxModelCalls(2))
                .build();
        assertLimit(agent, Limit.MODEL_CALLS, 2, 2);
        assertEquals(2, model.requests().size());
    }

    @Test
    void stopsAfterTooManyTokens() {
        Agent<String> agent = agent(Limits.defaults().withMaxTokens(100), (in, ctx) -> "ok",
                CALL_WAIT.withUsage(new Usage(80, 30)), text("never"));
        assertLimit(agent, Limit.TOKENS, 100, 110);
    }

    @Test
    void stopsAfterTooLong() {
        Agent<String> agent = agent(Limits.defaults().withMaxDuration(Duration.ofMillis(50)),
                (in, ctx) -> {
                    new CountDownLatch(1).await();
                    return "never";
                }, CALL_WAIT);
        RunResult<String> result = agent.run("Hi");
        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, result).limit());
        Spec.record(agent, result.run());
    }

    @Test
    void stopsWhenAgentsAreNestedTooDeeply() {
        Agent<String> inner = Agent.builder("inner").model(ScriptedModel.of()).build();
        Agent<String> outer = Agent.builder("outer")
                .model(ScriptedModel.of(toolCalls(toolCall("1", "inner", "{\"input\":\"x\"}"))))
                .tools(inner.asTool("Inner"))
                .limits(Limits.defaults().withMaxDepth(0))
                .build();
        assertLimit(outer, Limit.DEPTH, 0, 1);
    }

    @Test
    void callThrowsWhenThereIsNoAnswer() {
        Agent<String> agent = agent(
                Limits.defaults().withMaxModelCalls(1), (in, ctx) -> "ok", CALL_WAIT);
        IncompleteRunException e =
                assertThrows(IncompleteRunException.class, () -> agent.call("Hi"));
        assertInstanceOf(RunResult.LimitReached.class, e.result());
    }

    private static void assertLimit(Agent<?> agent, Limit limit, long allowed, long used) {
        RunResult<?> result = agent.run("Hi");
        assertEquals(limit, assertInstanceOf(RunResult.LimitReached.class, result).limit());
        JsonNode recorded = Spec.record(agent, result.run()).at("/run/limit");
        assertEquals(limit.name().toLowerCase(Locale.ROOT), recorded.get("name").asText());
        assertEquals(allowed, recorded.get("allowed").asLong());
        assertEquals(used, recorded.get("used").asLong());
    }

    private static Agent<String> agent(
            Limits limits, ToolFunction<Empty> body, ScriptedReply... replies) {
        return Agent.builder("agent")
                .model(ScriptedModel.of(replies))
                .tools(Tools.of("wait", "Wait", Empty.class, ToolEffect.READ_ONLY, body))
                .limits(limits)
                .build();
    }

    private static void cancelSoon(Cancellation cancellation) {
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(50);
                cancellation.cancel();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
