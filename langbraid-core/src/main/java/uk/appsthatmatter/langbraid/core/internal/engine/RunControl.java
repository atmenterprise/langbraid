// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * Decides when a run must stop. Counts usage against its own limits and those of every run above
 * it, and passes a stop down to the runs below it.
 */
final class RunControl implements AutoCloseable {

    private final RunControl parent;
    private final Limits limits;
    private final long startedNanos = System.nanoTime();
    private final Cancellation cancellation = new Cancellation();
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final Cancellation.Registration stopsWith;
    private final Thread deadline;

    private RunControl(RunControl parent, Limits limits, Cancellation request) {
        this.parent = parent;
        this.limits = limits;
        this.deadline = Thread.ofVirtual().name("langbraid-deadline").start(this::awaitDeadline);
        this.stopsWith = parent == null
                ? request.onCancel(() -> stop(Stop.CANCELLED))
                : parent.cancellation.onCancel(() -> stop(parent.reason()));
    }

    static RunControl root(Limits limits, Cancellation request) {
        return new RunControl(null, limits, request);
    }

    /**
     * Controls a resumed run. Model calls and tokens from earlier segments count towards the
     * limits. The time limit applies to each segment, so that time spent paused doesn't count.
     */
    static RunControl resumed(
            Limits limits, Cancellation request, int earlierModelCalls, Usage earlierUsage) {
        RunControl control = new RunControl(null, limits, request);
        control.modelCalls.set(earlierModelCalls);
        control.addUsage(earlierUsage);
        return control;
    }

    /** Starts controlling a run called by this one, unless that would nest agents too deeply. */
    RunControl child(Limits childLimits) {
        int depth = 1;
        for (RunControl run = this; run != null; run = run.parent, depth++) {
            if (depth > run.limits.maxDepth()) {
                run.stop(new Stop(Limit.DEPTH, run.limits.maxDepth(), depth));
            }
        }
        checkStopped();
        return new RunControl(this, childLimits, null);
    }

    /**
     * Controls a resumed run called by this one. Its earlier usage already counts towards this
     * run, so it is only added to the child's own counts.
     */
    RunControl childResumed(Limits childLimits, int earlierModelCalls, Usage earlierUsage) {
        RunControl control = child(childLimits);
        control.modelCalls.set(earlierModelCalls);
        control.inputTokens.set(earlierUsage.inputTokens());
        control.outputTokens.set(earlierUsage.outputTokens());
        return control;
    }

    Cancellation cancellation() {
        return cancellation;
    }

    /** Includes usage by the runs below this one. */
    Usage usage() {
        return new Usage(inputTokens.get(), outputTokens.get());
    }

    boolean isStopped() {
        return cancellation.isCancelled();
    }

    Stop reason() {
        Stop reason = stop.get();
        return reason == null ? Stop.CANCELLED : reason;
    }

    void cancel() {
        stop(Stop.CANCELLED);
    }

    void checkStopped() {
        if (isStopped()) {
            throw new RunStopped();
        }
    }

    void checkTokens() {
        for (RunControl run = this; run != null; run = run.parent) {
            long used = run.usage().totalTokens();
            if (used >= run.limits.maxTokens()) {
                run.stop(new Stop(Limit.TOKENS, run.limits.maxTokens(), used));
            }
        }
        checkStopped();
    }

    /** Stops the run because it reached a limit that this class doesn't count itself. */
    void reachLimit(Limit limit, long allowed, long used) {
        stop(new Stop(limit, allowed, used));
    }

    void countModelCall() {
        for (RunControl run = this; run != null; run = run.parent) {
            int allowed = run.limits.maxModelCalls();
            if (run.modelCalls.incrementAndGet() > allowed) {
                run.stop(new Stop(Limit.MODEL_CALLS, allowed, allowed));
            }
        }
        checkStopped();
    }

    void addUsage(Usage usage) {
        for (RunControl run = this; run != null; run = run.parent) {
            run.inputTokens.addAndGet(usage.inputTokens());
            run.outputTokens.addAndGet(usage.outputTokens());
        }
    }

    @Override
    public void close() {
        stopsWith.close();
        deadline.interrupt();
    }

    /** The first reason wins. */
    private void stop(Stop reason) {
        stop.compareAndSet(null, reason);
        cancellation.cancel();
    }

    private void awaitDeadline() {
        try {
            Thread.sleep(limits.maxDuration());
            long elapsed = Duration.ofNanos(System.nanoTime() - startedNanos).toMillis();
            stop(new Stop(Limit.DURATION, limits.maxDuration().toMillis(), elapsed));
        } catch (InterruptedException e) {
            // The run finished in time, so this thread can end.
        }
    }
}
