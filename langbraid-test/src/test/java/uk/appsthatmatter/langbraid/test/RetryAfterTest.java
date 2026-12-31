// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.model.ModelException;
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
    void theTimeLimitEndsTheWait() {
        RunResult<String> result = agent(Duration.ZERO, Duration.ofSeconds(Long.MAX_VALUE))
                .limits(Limits.defaults().withMaxDuration(Duration.ofMillis(100)))
                .build().run("Hi");

        assertEquals(Limit.DURATION,
                assertInstanceOf(RunResult.LimitReached.class, result).limit());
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
