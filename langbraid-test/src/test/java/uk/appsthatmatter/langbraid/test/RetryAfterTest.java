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

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunResult;

@Timeout(10)
class RetryAfterTest {

    private static AgentBuilder<String> agent(Duration policy, Duration asked) {
        ScriptedReply busy = (request, onDelta) -> {
            throw new ModelException("busy", true, asked, null);
        };
        return Agent.builder("a").model(ScriptedModel.of(busy, text("Done")))
                .retryPolicy(new RetryPolicy(2, policy));
    }

    @Test
    void waitsAtLeastAsLongAsTheProviderAsked() {
        assertTrue(millisToRun(Duration.ZERO, Duration.ofMillis(300)) >= 300);
        assertTrue(millisToRun(Duration.ofMillis(300), Duration.ofMillis(1)) >= 300);
    }

    @Test
    void theTimeLimitEndsTheRetryPolicysWait() {
        RunResult<String> result = agent(Duration.ofDays(1), null)
                .limits(Limits.defaults().withMaxDuration(Duration.ofMillis(100)))
                .build().run("Hi");

        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, result).limit());
    }

    @Test
    void failsAtOnceIfTheProviderAsksForLongerThanTheRunHasLeft() {
        for (Duration asked : List.of(
                Duration.ofMinutes(11), Duration.ofSeconds(Long.MAX_VALUE))) {
            AgentException e = assertThrows(AgentException.class,
                    () -> agent(Duration.ZERO, asked).build().run("Hi"));
            assertEquals("busy", assertInstanceOf(ModelException.class, e.getCause()).getMessage());
        }
    }

    @Test
    void aNestedRunAlsoCountsTheTimeOfTheRunThatCalledIt() {
        Agent<String> inner = agent(Duration.ZERO, Duration.ofMinutes(5)).build();
        Agent<String> outer = Agent.builder("outer")
                .model(ScriptedModel.of(
                        toolCalls(toolCall("1", "a", "{\"input\":\"x\"}")), text("Done")))
                .tools(inner.asTool("Inner"))
                .limits(Limits.defaults().withMaxDuration(Duration.ofMinutes(1)))
                .build();
        assertEquals("Done", outer.call("Hi"));
    }

    @Test
    void aNegativeWaitIsNoWait() {
        assertEquals(Optional.of(Duration.ZERO),
                new ModelException("busy", true, Duration.ofSeconds(-1), null).retryAfter());
        assertEquals(Optional.empty(), new ModelException("busy", true, null).retryAfter());
    }

    private static long millisToRun(Duration policy, Duration asked) {
        long started = System.nanoTime();
        assertEquals("Done", agent(policy, asked).build().call("Hi"));
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }
}
