// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.time.Duration;
import java.util.Objects;

/**
 * How an agent protects itself from a tool that is slow, overloaded or failing. Everything is off
 * unless it is set. The policy belongs to the agent and not to its definition, so changing it
 * doesn't stop earlier runs from resuming.
 *
 * <pre>{@code
 * agent.toolPolicy("search", ToolPolicy.none()
 *         .withTimeout(Duration.ofSeconds(20))
 *         .withMaxConcurrentCalls(4)
 *         .withCircuitBreaker(5, Duration.ofMinutes(1)));
 * }</pre>
 *
 * @param timeout how long one call may run, or null for no limit
 * @param maxConcurrentCalls how many calls may run at once, or null for no limit
 * @param circuitBreaker when to stop calling a failing tool, or null for never
 * @param cache how to reuse results, or null to always call the tool
 */
public record ToolPolicy(
        Duration timeout, Integer maxConcurrentCalls, CircuitBreaker circuitBreaker, Cache cache) {

    private static final ToolPolicy NONE = new ToolPolicy(null, null, null, null);

    /**
     * Stops calling a tool that keeps failing.
     *
     * @param failures how many calls in a row must fail
     * @param openFor how long to refuse calls before trying the tool again
     */
    public record CircuitBreaker(int failures, Duration openFor) {

        public CircuitBreaker {
            if (failures < 1 || !openFor.isPositive()) {
                throw new IllegalArgumentException("A circuit breaker needs positive settings");
            }
        }
    }

    /**
     * Keeps a tool's latest results.
     *
     * @param maxEntries how many results to keep
     * @param maxAge how long a result may be reused
     */
    public record Cache(int maxEntries, Duration maxAge) {

        public Cache {
            if (maxEntries < 1 || !maxAge.isPositive()) {
                throw new IllegalArgumentException("A cache needs positive settings");
            }
        }
    }

    public ToolPolicy {
        if (timeout != null && !timeout.isPositive()
                || maxConcurrentCalls != null && maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("A tool's limits must be positive");
        }
    }

    /** No limits, no circuit breaker and no cache. */
    public static ToolPolicy none() {
        return NONE;
    }

    /**
     * Interrupts a call that runs longer than this, and goes on without it. Waiting for other
     * calls to finish doesn't count.
     *
     * <p>The model is told that a {@code READ_ONLY} or {@code IDEMPOTENT} tool timed out. A
     * {@code SIDE_EFFECT} tool may already have taken effect, so the run pauses for a person to
     * decide, as it does after a crash.
     *
     * <p>The tool runs on a thread of its own, so it doesn't see thread-local values that an
     * interceptor set. An agent or graph used as a tool can't have a timeout: give it a
     * {@code maxDuration} limit instead.
     */
    public ToolPolicy withTimeout(Duration value) {
        return new ToolPolicy(Objects.requireNonNull(value, "timeout"),
                maxConcurrentCalls, circuitBreaker, cache);
    }

    /**
     * Lets only this many calls run at once, in all runs of the agent together. Others wait for
     * their turn, which counts towards the run's {@code maxDuration}. A call that was stopped
     * keeps its place until the tool really ends.
     */
    public ToolPolicy withMaxConcurrentCalls(int value) {
        return new ToolPolicy(timeout, value, circuitBreaker, cache);
    }

    /**
     * Refuses calls for a time after this many in a row have failed, in all runs of the agent
     * together. The model is told that the tool is unavailable. Then one call is let through: if
     * it works the tool is available again, and if it fails the wait starts again.
     *
     * <p>A call fails if the tool throws or times out. An error that the tool returns, invalid
     * arguments, a rejection and a cancelled run don't count. The state is kept in memory. A call
     * that had already started when its run was resumed is never refused, because it may have
     * taken effect.
     */
    public ToolPolicy withCircuitBreaker(int failures, Duration openFor) {
        return new ToolPolicy(
                timeout, maxConcurrentCalls, new CircuitBreaker(failures, openFor), cache);
    }

    /**
     * Reuses results in memory, for a {@code READ_ONLY} tool whose results depend only on its
     * arguments, the user and the tenant. Errors are never kept, and the oldest unused result
     * goes first when there are too many. Tool interceptors still run, and the journal still
     * holds every call and its result.
     *
     * <p>Users and tenants never share results. A run that doesn't say both who its user and who
     * its tenant is doesn't use the cache, because its results could belong to anyone.
     */
    public ToolPolicy withCache(int maxEntries, Duration maxAge) {
        return new ToolPolicy(
                timeout, maxConcurrentCalls, circuitBreaker, new Cache(maxEntries, maxAge));
    }
}
