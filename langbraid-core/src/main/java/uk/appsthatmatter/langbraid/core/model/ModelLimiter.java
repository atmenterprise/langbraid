// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Keeps calls to a provider within its rate limits. One limiter can be shared by any number of
 * models, agents and threads, whose calls wait for their turn in the order they were made.
 *
 * <pre>{@code
 * ModelLimiter limiter = ModelLimiter.builder()
 *         .requests(50, Duration.ofMinutes(1))
 *         .tokens(40_000, Duration.ofMinutes(1))
 *         .maxConcurrentCalls(4)
 *         .build();
 * ChatModel model = limiter.limit(provider);
 * }</pre>
 *
 * <p>When the provider asks for a wait, as {@link ModelException#retryAfter} says, every call
 * through the limiter waits that long. Waiting counts towards a run's {@code maxDuration}, and
 * stops when the run does.
 *
 * <p>While a call is in progress, it reserves its estimated input tokens and the most output it
 * may produce. For one period after it ends, it counts with the usage that the provider reported,
 * including cached tokens, or with the estimated input if it failed.
 *
 * <p>To use fallback models, limit each model and not the {@link FallbackModel}. A fallback
 * model passes over a model whose provider asked for a wait. Set {@link Builder#maxWait} so that
 * a call also moves on instead of waiting for long for the limits set here.
 */
public final class ModelLimiter {

    /** Waiting for another call to end, which can take any time. */
    private static final long UNKNOWN = Long.MAX_VALUE;

    /** The clock and how to wait, so that tests don't have to. */
    interface Time {

        /** Counts up from about zero. */
        long nanos();

        /** Waits for a signal, or until the time has passed. */
        void await(Condition changed, long nanos) throws InterruptedException;
    }

    private static final class SystemTime implements Time {

        private final long origin = System.nanoTime();

        @Override
        public long nanos() {
            return System.nanoTime() - origin;
        }

        @Override
        public void await(Condition changed, long nanos) throws InterruptedException {
            changed.awaitNanos(nanos);
        }
    }

    /** An amount per period. */
    private record Rate(long amount, Duration period) {

        private Rate {
            if (amount < 1 || !period.isPositive()) {
                throw new IllegalArgumentException("A rate limit must be positive");
            }
        }

        long periodNanos() {
            return ModelLimiter.nanos(period);
        }
    }

    /** A call in progress, and what it has reserved of the token limit. */
    private static final class Call {

        private final long startedAt;
        private final long tokens;

        private Call(long startedAt, long tokens) {
            this.startedAt = startedAt;
            this.tokens = tokens;
        }
    }

    /** What a call that ended has used. */
    private record Used(long endedAt, long tokens) {}

    /**
     * Thrown by a limiter for a call that it didn't let through, so the provider knows nothing
     * of it. It can only be retried if a wait would help.
     */
    static final class RefusedException extends ModelException {

        private static final long serialVersionUID = 1L;

        private RefusedException(String message, boolean retryable, Duration retryAfter) {
            super(message, retryable, retryAfter, null);
        }
    }

    private final Rate requestRate;
    private final Rate tokenRate;
    private final int maxConcurrentCalls;
    private final long maxWait;
    private final Time time;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** The calls that wait, in order. Only the first may start. */
    private final Deque<Object> waiting = new ArrayDeque<>();
    /** The calls that started in the latest period, oldest first. */
    private final Deque<Call> requests = new ArrayDeque<>();
    /** What was used by the calls that ended in the latest period, oldest first. */
    private final Deque<Used> used = new ArrayDeque<>();
    /** What was used in the latest period and is reserved by calls in progress. */
    private long takenTokens;
    private int calls;
    private long pausedUntil;

    private ModelLimiter(Builder builder, Time time) {
        this.requestRate = builder.requestRate;
        this.tokenRate = builder.tokenRate;
        this.maxConcurrentCalls = builder.maxConcurrentCalls;
        this.maxWait = builder.maxWait == null ? UNKNOWN : nanos(builder.maxWait);
        this.time = time;
    }

    /** Without any settings, a limiter only waits when the provider asks for it. */
    public static Builder builder() {
        return new Builder();
    }

    /** Configures a {@link ModelLimiter}. */
    public static final class Builder {

        private Rate requestRate;
        private Rate tokenRate;
        private int maxConcurrentCalls = Integer.MAX_VALUE;
        private Duration maxWait;

        private Builder() {}

        /** The most requests to start in any period of this length. */
        public Builder requests(int amount, Duration period) {
            requestRate = new Rate(amount, period);
            return this;
        }

        /**
         * The most tokens to use in any period of this length, input and output together. A
         * request whose estimated input alone is larger fails instead of waiting for ever. A
         * {@link FallbackModel} then tries its next model.
         */
        public Builder tokens(long amount, Duration period) {
            tokenRate = new Rate(amount, period);
            return this;
        }

        /** The most calls to have in progress at once. */
        public Builder maxConcurrentCalls(int value) {
            if (value < 1) {
                throw new IllegalArgumentException("maxConcurrentCalls must be positive");
            }
            maxConcurrentCalls = value;
            return this;
        }

        /**
         * The longest a call may wait for its turn. After that, or as soon as it is clear that
         * it would take longer, it fails with a retryable {@link ModelException}, so that a
         * {@link FallbackModel} tries its next model. By default a call waits as long as it
         * has to.
         */
        public Builder maxWait(Duration value) {
            if (value.isNegative()) {
                throw new IllegalArgumentException("maxWait must not be negative");
            }
            maxWait = value;
            return this;
        }

        public ModelLimiter build() {
            return build(new SystemTime());
        }

        ModelLimiter build(Time time) {
            return new ModelLimiter(this, time);
        }
    }

    /**
     * Returns the same model, whose calls wait for this limiter. Counting tokens isn't limited.
     *
     * @throws IllegalArgumentException if this limiter already limits the model, or it is a
     *     fallback model
     */
    public ChatModel limit(ChatModel model) {
        Objects.requireNonNull(model, "model");
        if (model instanceof FallbackModel) {
            throw new IllegalArgumentException(
                    "Limit each model of a fallback model, not the fallback model itself");
        }
        for (ChatModel each = model; each instanceof Limited limited; each = limited.model) {
            if (limited.limiter == this) {
                throw new IllegalArgumentException("The model already uses this limiter");
            }
        }
        return new Limited(this, model);
    }

    static final class Limited implements ChatModel {

        private final ModelLimiter limiter;
        private final ChatModel model;

        private Limited(ModelLimiter limiter, ChatModel model) {
            this.limiter = limiter;
            this.model = model;
        }

        @Override
        public ModelInfo info() {
            return model.info();
        }

        /** How many nanoseconds the provider's latest request to wait still lasts, or 0. */
        long pauseLeft() {
            long inner = model instanceof Limited limited ? limited.pauseLeft() : 0;
            return Math.max(limiter.pauseLeft(), inner);
        }

        @Override
        public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                throws ModelException {
            long input = request.estimatedInputTokens();
            Call call = limiter.start(input, request.maxOutputTokens());
            long used = input;
            try {
                ChatResponse response = model.chat(request, onDelta);
                used = response.usage().totalTokens();
                return response;
            } catch (ModelException e) {
                if (e instanceof RefusedException) {
                    // Another limiter inside this one refused, so nothing was sent.
                    limiter.forget(call);
                    used = 0;
                } else if (e.retryAfter().isPresent()) {
                    limiter.pause(e.retryAfter().get());
                }
                throw e;
            } finally {
                limiter.end(call, used);
            }
        }

        @Override
        public OptionalLong countTokens(ChatRequest request) throws ModelException {
            return model.countTokens(request);
        }
    }

    /** Waits until a call may start, and takes what it needs. */
    private Call start(long input, long maxOutput) throws ModelException {
        if (tokenRate != null && input > tokenRate.amount()) {
            throw new RefusedException("The request has about " + input + " input tokens, but the"
                    + " model limiter allows only " + tokenRate.amount() + " in "
                    + tokenRate.period(), false, null);
        }
        long tokens = tokenRate == null ? 0 : Math.min(tokenRate.amount(), input + maxOutput);
        Object turn = new Object();
        lock.lock();
        try {
            waiting.addLast(turn);
            long asked = time.nanos();
            while (true) {
                long now = time.nanos();
                long wait = waitFor(tokens, now);
                boolean first = waiting.peekFirst() == turn;
                if (first && wait == 0) {
                    return take(tokens, now);
                }
                long left = maxWait == UNKNOWN ? UNKNOWN : maxWait - (now - asked);
                if (left <= 0 || wait != UNKNOWN && wait > left) {
                    throw new RefusedException(
                            "The model limiter would wait for too long", true,
                            wait == UNKNOWN || wait == 0 ? null : Duration.ofNanos(wait));
                }
                time.await(changed, Math.min(left, first ? wait : UNKNOWN));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for the model limiter", false, e);
        } finally {
            waiting.remove(turn);
            changed.signalAll();
            lock.unlock();
        }
    }

    /** How long a call must still wait at least, ignoring those before it. */
    private long waitFor(long tokens, long now) {
        long wait = Math.max(0, pausedUntil - now);
        if (requestRate != null) {
            long period = requestRate.periodNanos();
            while (!requests.isEmpty() && now - requests.peekFirst().startedAt >= period) {
                requests.removeFirst();
            }
            if (requests.size() >= requestRate.amount()) {
                wait = Math.max(wait, period - (now - requests.peekFirst().startedAt));
            }
        }
        boolean mustWaitForACall = calls >= maxConcurrentCalls;
        if (tokenRate != null) {
            long forTokens = waitForTokens(tokens, now);
            if (forTokens == UNKNOWN) {
                mustWaitForACall = true;
            } else {
                wait = Math.max(wait, forTokens);
            }
        }
        return wait == 0 && mustWaitForACall ? UNKNOWN : wait;
    }

    /** Unknown if the tokens are reserved by calls in progress, which can take any time. */
    private long waitForTokens(long tokens, long now) {
        long period = tokenRate.periodNanos();
        while (!used.isEmpty() && now - used.peekFirst().endedAt() >= period) {
            takenTokens -= used.removeFirst().tokens();
        }
        long tooMany = takenTokens + tokens - tokenRate.amount();
        if (tooMany <= 0) {
            return 0;
        }
        for (Used each : used) {
            tooMany -= each.tokens();
            if (tooMany <= 0) {
                return period - (now - each.endedAt());
            }
        }
        return UNKNOWN;
    }

    private Call take(long tokens, long now) {
        Call call = new Call(now, tokens);
        calls++;
        takenTokens += tokens;
        if (requestRate != null) {
            requests.addLast(call);
        }
        return call;
    }

    /** Lets the next call start, and replaces what was reserved with what was used. */
    private void end(Call call, long usedTokens) {
        lock.lock();
        try {
            calls--;
            if (tokenRate != null) {
                takenTokens += usedTokens - call.tokens;
                used.addLast(new Used(time.nanos(), usedTokens));
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** The request was never sent. */
    private void forget(Call call) {
        lock.lock();
        try {
            requests.remove(call);
        } finally {
            lock.unlock();
        }
    }

    /** The provider asked for a wait, which applies to every call that hasn't started. */
    private void pause(Duration wait) {
        lock.lock();
        try {
            // Half the range, so that adding the current time can't overflow.
            pausedUntil = Math.max(pausedUntil,
                    time.nanos() + Math.min(nanos(wait), Long.MAX_VALUE / 2));
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private long pauseLeft() {
        lock.lock();
        try {
            return Math.max(0, pausedUntil - time.nanos());
        } finally {
            lock.unlock();
        }
    }

    static long nanos(Duration duration) {
        return TimeUnit.NANOSECONDS.convert(duration);
    }
}
