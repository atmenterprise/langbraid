// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.Price;
import uk.appsthatmatter.langbraid.core.model.Prices;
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
    private final Prices prices;
    /** Millionths of the prices' currency, spent and reserved, including runs below this one. */
    private final AtomicLong spentCost = new AtomicLong();
    private final AtomicLong reservedCost = new AtomicLong();
    private final long startedNanos = System.nanoTime();
    private final Cancellation cancellation = new Cancellation();
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicReference<Usage> used = new AtomicReference<>(Usage.NONE);
    private final Cancellation.Registration stopsWith;
    private final Thread deadline;

    private RunControl(RunControl parent, Limits limits, Prices prices, Cancellation request) {
        this.parent = parent;
        this.limits = limits;
        // A run with no prices of its own uses those of the run that called it.
        this.prices = prices.isEmpty() && parent != null ? parent.prices : prices;
        this.deadline = Thread.ofVirtual().name("langbraid-deadline").start(this::awaitDeadline);
        this.stopsWith = parent == null
                ? request.onCancel(() -> stop(Stop.CANCELLED))
                : parent.cancellation.onCancel(() -> stop(parent.reason()));
    }

    static RunControl root(Limits limits, Prices prices, Cancellation request) {
        return new RunControl(null, limits, prices, request);
    }

    /**
     * Controls a resumed run. Model calls and tokens from earlier segments count towards the
     * limits. The time limit applies to each segment, so that time spent paused doesn't count.
     */
    static RunControl resumed(Limits limits, Prices prices, Cancellation request,
            int earlierModelCalls, Usage earlierUsage, long earlierCost) {
        RunControl control = new RunControl(null, limits, prices, request);
        control.modelCalls.set(earlierModelCalls);
        control.addUsage(earlierUsage);
        control.spentCost.set(earlierCost);
        return control;
    }

    /** Starts controlling a run called by this one, unless that would nest agents too deeply. */
    RunControl child(Limits childLimits, Prices childPrices) {
        int depth = 1;
        for (RunControl run = this; run != null; run = run.parent, depth++) {
            if (depth > run.limits.maxDepth()) {
                run.stop(new Stop(Limit.DEPTH, run.limits.maxDepth(), depth));
            }
        }
        checkStopped();
        return new RunControl(this, childLimits, childPrices, null);
    }

    /**
     * Controls a resumed run called by this one. Its earlier usage already counts towards this
     * run, so it is only added to the child's own counts.
     */
    RunControl childResumed(Limits childLimits, Prices childPrices, int earlierModelCalls,
            Usage earlierUsage, long earlierCost) {
        RunControl control = child(childLimits, childPrices);
        control.modelCalls.set(earlierModelCalls);
        control.used.set(earlierUsage);
        control.spentCost.set(earlierCost);
        return control;
    }

    /** The prices of this run's models, or of the run that called it. */
    Prices prices() {
        return prices;
    }

    /** Millionths of the prices' currency spent, including by the runs below this one. */
    long cost() {
        return spentCost.get();
    }

    /**
     * Reserves what a model call could cost, against this run's cost limit and those above it.
     * Stops the run instead if the call could take a run past its limit.
     *
     * @return the reservation, to release when the call ends
     * @throws IllegalStateException if a cost limit applies but the model has no price
     */
    long reserveCost(ModelInfo model, long estimatedInputTokens, long maxOutputTokens) {
        if (!hasCostLimit()) {
            return 0;
        }
        Price price = prices.find(model).orElseThrow(() -> new IllegalStateException(
                "A cost limit applies, but there is no price for model " + model.provider()
                        + "/" + model.model()));
        long reserved = micros(price.highestCost(estimatedInputTokens, maxOutputTokens));
        for (RunControl run = this; run != null; run = run.parent) {
            long used = run.spentCost.get() + run.reservedCost.addAndGet(reserved);
            BigDecimal allowed = run.limits.maxCost();
            if (allowed != null && used > micros(allowed)) {
                run.stop(new Stop(Limit.COST, micros(allowed), used));
            }
        }
        if (isStopped()) {
            releaseCost(reserved);
            checkStopped();
        }
        return reserved;
    }

    void releaseCost(long reserved) {
        for (RunControl run = this; run != null; run = run.parent) {
            run.reservedCost.addAndGet(-reserved);
        }
    }

    /**
     * Counts what a model call cost.
     *
     * @return the cost and the price used, or null if there is no price for the model
     */
    JournalEvent.ModelCost addCost(ModelInfo model, Usage usage) {
        Price price = prices.find(model).orElse(null);
        if (price == null) {
            return null;
        }
        BigDecimal amount = price.cost(usage);
        long spent = micros(amount);
        for (RunControl run = this; run != null; run = run.parent) {
            run.spentCost.addAndGet(spent);
        }
        return new JournalEvent.ModelCost(model.provider(), model.model(), prices.currency(),
                price.inputPerMillionTokens(), price.outputPerMillionTokens(), amount,
                price.cacheReadPerMillionTokens(), price.cacheWritePerMillionTokens());
    }

    /** What the run has cost so far, or null if it has no prices and spent nothing. */
    JournalEvent.RunCost runCost() {
        long spent = spentCost.get();
        if (prices.currency() == null && spent == 0) {
            return null;
        }
        BigDecimal amount = BigDecimal.valueOf(spent, 6).stripTrailingZeros();
        return new JournalEvent.RunCost(
                prices.currency(), amount.scale() < 0 ? amount.setScale(0) : amount);
    }

    private boolean hasCostLimit() {
        for (RunControl run = this; run != null; run = run.parent) {
            if (run.limits.maxCost() != null) {
                return true;
            }
        }
        return false;
    }

    /** Millionths, rounded up so that a limit is never passed by rounding. */
    static long micros(BigDecimal amount) {
        return amount.movePointRight(6).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    Cancellation cancellation() {
        return cancellation;
    }

    /** How long this run may still take, within its own time limit and those above it. */
    Duration remainingTime() {
        Duration shortest = null;
        for (RunControl run = this; run != null; run = run.parent) {
            Duration left = run.limits.maxDuration()
                    .minusNanos(System.nanoTime() - run.startedNanos);
            shortest = shortest == null || left.compareTo(shortest) < 0 ? left : shortest;
        }
        return shortest;
    }

    /** How many requests were sent, including by the runs below this one. */
    int modelCalls() {
        return modelCalls.get();
    }

    /** Includes usage by the runs below this one. */
    Usage usage() {
        return used.get();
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
            run.used.accumulateAndGet(usage, Usage::plus);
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
