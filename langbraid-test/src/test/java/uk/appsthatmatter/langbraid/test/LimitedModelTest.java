// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelLimiter;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/** Agents that share a {@link ModelLimiter}. */
@Timeout(10)
class LimitedModelTest {

    private final ModelLimiter limiter =
            ModelLimiter.builder().requests(1, Duration.ofHours(1)).build();
    private final ScriptedModel model = ScriptedModel.of(text("He", "llo"), text("too many"));
    private final ChatModel limited = limiter.limit(model);

    @Test
    void waitingCountsTowardsMaxDurationForEveryAgent() {
        Events events = new Events();
        Agent.builder("a").model(limited).build().run("Hi", events);
        assertTrue(events.summary().contains("text He"), events.summary()::toString);

        RunResult<String> result = Agent.builder("b").model(limited)
                .limits(Limits.defaults().withMaxDuration(Duration.ofMillis(100)))
                .build().run("Hi");
        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, result).limit());
        assertEquals(1, model.requests().size());
    }

    @Test
    void waitingStopsOnCancellation() {
        Agent<String> agent = Agent.builder("a").model(limited).build();
        agent.call("Hi");
        Cancellation cancellation = new Cancellation();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            cancellation.cancel();
        });
        assertInstanceOf(RunResult.Cancelled.class,
                agent.run("Hi", RunOptions.defaults().withCancellation(cancellation)));
        assertEquals(1, model.requests().size());
    }

    @Test
    void aLimitedModelCanFallBack() {
        ModelLimiter impatient = ModelLimiter.builder()
                .requests(1, Duration.ofHours(1)).maxWait(Duration.ZERO).build();
        ScriptedModel backup = ScriptedModel.of(text("from backup")).withName("two", "backup");
        Agent<String> agent = Agent.builder("a")
                .model(FallbackModel.of(impatient.limit(model), backup)).build();
        assertEquals("Hello", agent.call("Hi"));
        RunResult<String> second = agent.run("Hi");
        assertEquals("from backup", ((RunResult.Completed<String>) second).output());
        assertEquals("two", Spec.record(agent, second.run())
                .at("/operations/0/provider").asText());
    }

    @Test
    void aRequestLargerThanTheTokenLimitFailsTheRun() {
        ScriptedModel unused = ScriptedModel.of();
        Agent<String> agent = Agent.builder("a").model(ModelLimiter.builder()
                .tokens(10, Duration.ofHours(1)).build().limit(unused)).build();
        AgentException e = assertThrows(AgentException.class, () -> agent.run("x".repeat(100)));
        assertTrue(e.getMessage().contains("allows only 10"), e::getMessage);
        assertEquals(List.of(), unused.requests());
    }
}
