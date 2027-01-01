// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;

/** Applies one tool's policy to its calls, from every run of the agent. */
final class ToolGuard {

    private final ToolPolicy policy;
    /** Null without a limit. Fair, so that no call waits for ever. */
    private final Semaphore slots;
    private final ToolBreaker breaker;
    private final ToolCache cache;

    /** @param nanos a clock like {@link System#nanoTime} */
    ToolGuard(ToolPolicy policy, LongSupplier nanos) {
        this.policy = policy;
        this.slots = policy.maxConcurrentCalls() == null
                ? null
                : new Semaphore(policy.maxConcurrentCalls(), true);
        this.breaker = policy.circuitBreaker() == null
                ? null
                : new ToolBreaker(policy.circuitBreaker(), nanos);
        this.cache = policy.cache() == null ? null : new ToolCache(policy.cache(), nanos);
    }

    ToolPolicy policy() {
        return policy;
    }

    /** Returns an earlier result for the same user, tenant and arguments, or null. */
    ToolOutput cached(String argumentsJson, RunContext context) {
        return cache == null ? null : cache.find(argumentsJson, context);
    }

    /** Keeps a result for later calls, if the tool has a cache and it isn't an error. */
    void keep(String argumentsJson, RunContext context, ToolOutput output) {
        if (cache != null && output != null && !output.error()) {
            cache.put(argumentsJson, context, output);
        }
    }

    /**
     * Waits until the call may start.
     *
     * @param mustRun whether to let the call through even if the tool keeps failing
     * @return null if the tool keeps failing and must not be called now
     */
    Start start(boolean mustRun) throws InterruptedException {
        if (breaker != null && !mustRun && breaker.refuses()) {
            // Nothing to wait for.
            return null;
        }
        if (slots != null) {
            slots.acquire();
        }
        ToolBreaker.Permit permit = breaker == null ? null : breaker.start(mustRun);
        if (breaker != null && permit == null) {
            // It failed again while this call waited.
            release();
            return null;
        }
        return new Start(permit);
    }

    private void release() {
        if (slots != null) {
            slots.release();
        }
    }

    /** A call that may run. Say once how it went, and when the tool has really ended. */
    final class Start {

        private final ToolBreaker.Permit permit;
        private final AtomicBoolean ended = new AtomicBoolean();

        private Start(ToolBreaker.Permit permit) {
            this.permit = permit;
        }

        void succeeded() {
            if (breaker != null) {
                breaker.succeeded(permit);
            }
        }

        void failed() {
            if (breaker != null) {
                breaker.failed(permit);
            }
        }

        /** The call says nothing about whether the tool works, for example if it was cancelled. */
        void undecided() {
            if (breaker != null) {
                breaker.undecided(permit);
            }
        }

        /** Lets the next call start. */
        void ended() {
            if (ended.compareAndSet(false, true)) {
                release();
            }
        }
    }
}
