// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Tries models in order. It moves to the next model only when a model fails with a temporary
 * error before sending any output, so an answer never mixes output from two models. A failure
 * after output has started ends the attempt, and the agent's retry policy starts again with the
 * first model.
 *
 * <p>A model whose provider asked for a wait is passed over until then, in every call, as long as
 * another model is ready sooner. So when every model fails, the next attempt only has to wait for
 * the model that is ready first, however long the others asked for. An agent's last attempt also
 * waits for the next of the others, if the run has enough time left, in case the first to be
 * ready keeps failing.
 *
 * <p>Run records show each move, with the reason for leaving the model.
 *
 * <pre>{@code
 * ChatModel model = FallbackModel.of(primary, backup);
 * }</pre>
 */
public final class FallbackModel implements ChatModel {

    /** The wait of a model that can't take the request at all. */
    private static final long NEVER = Long.MAX_VALUE;

    private final List<ChatModel> models;
    private final ModelInfo info;
    private final LongSupplier nanos;
    /** When each model may be called again, because its provider asked for a wait. */
    private final AtomicLongArray readyAt;

    /** @param nanos a clock that counts up from about zero */
    FallbackModel(List<ChatModel> models, LongSupplier nanos) {
        this.models = List.copyOf(models);
        this.nanos = nanos;
        this.readyAt = new AtomicLongArray(models.size());
        Set<ModelInfo.Capability> shared = EnumSet.allOf(ModelInfo.Capability.class);
        for (ChatModel model : this.models) {
            shared.retainAll(model.info().capabilities());
        }
        ModelInfo first = this.models.getFirst().info();
        Long smallestWindow = this.models.stream()
                .map(model -> model.info().contextWindow())
                .filter(Objects::nonNull)
                .min(Long::compare)
                .orElse(null);
        this.info = new ModelInfo(first.provider(), first.model(), shared, smallestWindow);
    }

    /** @throws IllegalArgumentException if a model is itself a fallback model */
    public static FallbackModel of(ChatModel first, ChatModel... others) {
        List<ChatModel> models = new ArrayList<>();
        models.add(Objects.requireNonNull(first, "first"));
        for (ChatModel other : others) {
            models.add(Objects.requireNonNull(other, "model"));
        }
        for (ChatModel model : models) {
            if (model instanceof FallbackModel) {
                throw new IllegalArgumentException("Fallback models can't be nested");
            }
        }
        long origin = System.nanoTime();
        return new FallbackModel(models, () -> System.nanoTime() - origin);
    }

    /** The models, in the order they are tried. */
    public List<ChatModel> models() {
        return models;
    }

    /**
     * The first model's names, with only the capabilities that every model has, and the smallest
     * context window that is known, so that a request can go to any of the models.
     */
    @Override
    public ModelInfo info() {
        return info;
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return chat(request, onDelta, new Listener() { });
    }

    /** Calls the models in order, telling the listener about each attempt. */
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta, Listener listener)
            throws ModelException {
        // What limiters asked for in this attempt. It depends on the request, so it isn't kept.
        long[] refusedFor = new long[models.size()];
        int index = next(-1, refusedFor);
        if (index > 0) {
            // The first model is left like one that failed, so that the run record says why.
            listener.switching(models.getFirst(), models.get(index), new ModelException(
                    "Not called, because its provider asked for a wait", true, null));
        }
        ModelException temporary = null;
        while (true) {
            ChatModel model = models.get(index);
            listener.attempting(model);
            boolean[] streamed = {false};
            try {
                return model.chat(request, delta -> {
                    streamed[0] = true;
                    onDelta.accept(delta);
                });
            } catch (ModelException e) {
                boolean refused = e instanceof ModelLimiter.RefusedException;
                if (!e.retryable() && !refused) {
                    throw e;
                }
                long asked = ModelLimiter.nanos(e.retryAfter().orElse(Duration.ZERO));
                if (refused) {
                    // A request that is too large for its limiter will never fit.
                    refusedFor[index] = e.retryable() ? asked : NEVER;
                } else {
                    // Half the range, so that adding the current time can't overflow.
                    long until = nanos.getAsLong() + Math.min(asked, Long.MAX_VALUE / 2);
                    readyAt.accumulateAndGet(index, until, Math::max);
                }
                temporary = e.retryable() ? e : temporary;
                int next = next(index, refusedFor);
                if (streamed[0] || next == models.size()) {
                    throw temporary == null ? e : lastFailure(temporary, refusedFor, listener);
                }
                listener.switching(model, models.get(next), e);
                index = next;
            }
        }
    }

    /**
     * The next model to call after this one, or the number of models if there is none. Passes
     * over models that must wait for longer than another, so the one that is ready first is
     * never passed over.
     */
    private int next(int index, long[] refusedFor) {
        // Taken once, because other threads change the waits.
        long[] waits = waits(refusedFor);
        long shortest = Arrays.stream(waits).min().orElse(0);
        int next = index + 1;
        while (next < waits.length && waits[next] > shortest) {
            next++;
        }
        return next;
    }

    /** How many nanoseconds each model must still wait, or 0 if it can be called. */
    private long[] waits(long[] refusedFor) {
        long now = nanos.getAsLong();
        long[] waits = new long[models.size()];
        for (int index = 0; index < waits.length; index++) {
            long pause = models.get(index) instanceof ModelLimiter.Limited limited
                    ? limited.pauseLeft()
                    : 0;
            waits[index] = Math.max(refusedFor[index], Math.max(pause, readyAt.get(index) - now));
        }
        return waits;
    }

    /** The failure, asking for no more than the wait until one of the models is ready. */
    private ModelException lastFailure(
            ModelException failure, long[] refusedFor, Listener listener) {
        long[] waits = waits(refusedFor);
        long shortest = Arrays.stream(waits).min().orElse(0);
        if (shortest == 0) {
            Arrays.stream(waits).filter(wait -> wait > 0 && wait != NEVER).min()
                    .ifPresent(wait -> listener.othersWait(Duration.ofNanos(wait)));
        }
        if (models.size() == 1 || shortest == 0 && failure.retryAfter().isEmpty()) {
            return failure;
        }
        return new ModelException(failure.getMessage(), true,
                shortest == 0 ? null : Duration.ofNanos(shortest), failure);
    }

    /**
     * The highest of the models' counts, because any of them may answer. Models that can't count
     * are left out, and so are those that fail to if another model can.
     *
     * @throws ModelException if no model could count, and at least one failed to
     */
    @Override
    public OptionalLong countTokens(ChatRequest request) throws ModelException {
        OptionalLong highest = OptionalLong.empty();
        ModelException failure = null;
        for (ChatModel model : models) {
            try {
                OptionalLong count = model.countTokens(request);
                if (count.isPresent()) {
                    highest = OptionalLong.of(Math.max(highest.orElse(0), count.getAsLong()));
                }
            } catch (ModelException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                failure = failure == null ? e : failure;
            }
        }
        if (highest.isEmpty() && failure != null) {
            throw failure;
        }
        return highest;
    }

    /** Learns which model is being called. */
    public interface Listener {

        /** Called before each model that is called. */
        default void attempting(ChatModel model) { }

        /**
         * Called before the attempt fails, if a model can be tried again at once but others
         * asked for a wait and were not all given a chance.
         *
         * @param wait how long until the next of the others is ready
         */
        default void othersWait(Duration wait) { }

        /**
         * Called when a model failed before sending output, and the next will be tried. Also
         * called when the first model is passed over, because its provider asked for a wait.
         */
        default void switching(ChatModel from, ChatModel to, ModelException reason) { }
    }
}
