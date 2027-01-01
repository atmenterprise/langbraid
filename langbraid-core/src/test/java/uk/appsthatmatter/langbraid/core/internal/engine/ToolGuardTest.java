// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;

/** The circuit breaker and the cache, with a clock that the tests move. */
@Timeout(10)
class ToolGuardTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);

    /** Starts just before the clock's largest value, which {@code nanoTime} may do too. */
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 5);

    private ToolGuard guard(ToolPolicy policy) {
        return new ToolGuard(policy, clock::get);
    }

    private void pass(Duration time) {
        clock.addAndGet(time.toNanos());
    }

    private static void fail(ToolGuard guard) throws InterruptedException {
        ToolGuard.Start start = guard.start(false);
        start.failed();
        start.ended();
    }

    @Test
    void opensAfterFailuresInARow() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(2, MINUTE));
        fail(guard);
        guard.start(false).succeeded();
        fail(guard);
        guard.start(false).undecided();
        assertNotNull(guard.start(false));
        fail(guard);
        assertNull(guard.start(false));
    }

    @Test
    void letsOneTrialThroughAndClosesIfItWorks() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        fail(guard);
        pass(MINUTE.minusNanos(1));
        assertNull(guard.start(false));
        pass(Duration.ofNanos(1));
        ToolGuard.Start trial = guard.start(false);
        assertNotNull(trial);
        assertNull(guard.start(false), "only one trial at a time");
        trial.succeeded();
        assertNotNull(guard.start(false));
    }

    @Test
    void aFailedTrialStartsTheWaitAgain() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        fail(guard);
        pass(MINUTE);
        fail(guard);
        pass(MINUTE.minusNanos(1));
        assertNull(guard.start(false));
        pass(Duration.ofNanos(1));
        assertNotNull(guard.start(false));
    }

    @Test
    void aTrialWithoutAResultLetsAnotherThrough() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        fail(guard);
        pass(MINUTE);
        guard.start(false).undecided();
        ToolGuard.Start hanging = guard.start(false);
        assertNotNull(hanging);
        assertNull(guard.start(false));
        pass(MINUTE);
        ToolGuard.Start next = guard.start(false);
        assertNotNull(next, "a trial that never ends is given up");
        hanging.failed();
        next.succeeded();
        assertNotNull(guard.start(false));
    }

    @Test
    void aSlowTrialStillClosesItWhenItWorks() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        fail(guard);
        pass(MINUTE);
        ToolGuard.Start slow = guard.start(false);
        pass(MINUTE);
        assertNotNull(guard.start(false));
        slow.succeeded();
        assertNotNull(guard.start(false));
    }

    @Test
    void callsFromBeforeItOpenedDoNotCount() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        ToolGuard.Start slow = guard.start(false);
        ToolGuard.Start slower = guard.start(false);
        fail(guard);
        slow.succeeded();
        assertNull(guard.start(false));
        pass(MINUTE);
        guard.start(false).succeeded();
        slower.failed();
        assertNotNull(guard.start(false));
    }

    @Test
    void aCallThatMustRunIsNeverRefused() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none().withCircuitBreaker(1, MINUTE));
        fail(guard);
        ToolGuard.Start start = guard.start(true);
        assertNotNull(start);
        start.succeeded();
        assertNull(guard.start(false), "it was not the trial");
    }

    @Test
    void refusedCallsTakeNoPlace() throws Exception {
        ToolGuard guard = guard(ToolPolicy.none()
                .withCircuitBreaker(1, MINUTE).withMaxConcurrentCalls(1));
        fail(guard);
        assertNull(guard.start(false));
        pass(MINUTE);
        ToolGuard.Start trial = guard.start(false);
        trial.succeeded();
        trial.ended();
        trial.ended();
        guard.start(false).ended();
    }

    @Test
    void cachesByEqualArgumentsUserAndTenant() {
        ToolGuard guard = guard(ToolPolicy.none().withCache(10, MINUTE));
        ToolOutput output = ToolOutput.of("found");
        String arguments = "{\"a\":1,\"b\":{\"c\":2.5,\"d\":[1,2]}}";
        guard.keep(arguments, context("ann", "acme"), output);

        assertEquals(output, guard.cached(
                "{ \"b\": {\"d\":[1,2],\"c\":2.50}, \"a\":1 }", context("ann", "acme")));
        assertNull(guard.cached(
                "{\"a\":1,\"b\":{\"c\":2.5,\"d\":[2,1]}}", context("ann", "acme")));
        assertNull(guard.cached(arguments, context("bob", "acme")));
        assertNull(guard.cached(arguments, context("ann", "other")));
        assertNull(guard.cached(arguments, context("acme", "ann")));
    }

    @Test
    void numbersThatADoubleCannotTellApartAreDifferent() {
        ToolGuard guard = guard(ToolPolicy.none().withCache(10, MINUTE));
        guard.keep("{\"a\":0.10000000000000000001}", context("ann", "acme"), ToolOutput.of("x"));
        assertNull(guard.cached("{\"a\":0.1}", context("ann", "acme")));
        String tiny = "{\"a\":1e-10000}";
        guard.keep(tiny, context("ann", "acme"), ToolOutput.of("tiny"));
        assertEquals(ToolOutput.of("tiny"), guard.cached(tiny, context("ann", "acme")));
    }

    @Test
    void neverCachesWithoutBothAUserAndATenant() {
        ToolGuard guard = guard(ToolPolicy.none().withCache(10, MINUTE));
        for (RunContext context : new RunContext[] {
                context(null, null), context("ann", null), context(null, "acme")}) {
            guard.keep("{}", context, ToolOutput.of("x"));
            assertNull(guard.cached("{}", context));
        }
    }

    @Test
    void theCacheIsBoundedAndNeverHoldsErrors() {
        ToolGuard guard = guard(ToolPolicy.none().withCache(2, MINUTE));
        RunContext ann = context("ann", "acme");
        guard.keep("0", ann, ToolOutput.error("broken"));
        assertNull(guard.cached("0", ann));
        guard.keep("1", ann, ToolOutput.of("1"));
        guard.keep("2", ann, ToolOutput.of("2"));
        guard.cached("1", ann);
        guard.keep("3", ann, ToolOutput.of("3"));
        assertNull(guard.cached("2", ann), "the least recently used goes first");
        assertNotNull(guard.cached("1", ann));
        pass(MINUTE);
        assertNull(guard.cached("1", ann));
        assertNull(guard.cached("3", ann));
    }

    private static RunContext context(String user, String tenant) {
        return new RunContext() {
            @Override
            public RunId runId() {
                return new RunId("run");
            }

            @Override
            public String agentName() {
                return "agent";
            }

            @Override
            public Cancellation cancellation() {
                return new Cancellation();
            }

            @Override
            public String user() {
                return user;
            }

            @Override
            public String tenant() {
                return tenant;
            }
        };
    }
}
