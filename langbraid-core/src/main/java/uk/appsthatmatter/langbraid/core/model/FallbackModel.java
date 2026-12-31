// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Tries models in order. It moves to the next model only when a model fails with a temporary
 * error before sending any output, so an answer never mixes output from two models. A failure
 * after output has started ends the attempt, and the agent's retry policy starts again with the
 * first model. That waits as long as the longest any of the failed models asked for.
 *
 * <p>Run records show each move, with the reason for leaving the model.
 *
 * <pre>{@code
 * ChatModel model = FallbackModel.of(primary, backup);
 * }</pre>
 */
public final class FallbackModel implements ChatModel {

    private final List<ChatModel> models;
    private final ModelInfo info;

    private FallbackModel(List<ChatModel> models) {
        this.models = List.copyOf(models);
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
        return new FallbackModel(models);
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
        Duration longestWait = Duration.ZERO;
        for (int index = 0; ; index++) {
            ChatModel model = models.get(index);
            if (index > 0) {
                listener.attempting(model);
            }
            boolean[] streamed = {false};
            try {
                return model.chat(request, delta -> {
                    streamed[0] = true;
                    onDelta.accept(delta);
                });
            } catch (ModelException e) {
                if (!e.retryable()) {
                    throw e;
                }
                Duration wait = e.retryAfter().orElse(Duration.ZERO);
                if (streamed[0] || index == models.size() - 1) {
                    // The next attempt calls the earlier models again.
                    throw wait.compareTo(longestWait) >= 0
                            ? e
                            : new ModelException(e.getMessage(), true, longestWait, e);
                }
                longestWait = wait.compareTo(longestWait) > 0 ? wait : longestWait;
                listener.switching(model, models.get(index + 1), e);
            }
        }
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

        /** Called before each model after the first. */
        default void attempting(ChatModel model) { }

        /** Called when a model failed before sending output, and the next will be tried. */
        default void switching(ChatModel from, ChatModel to, ModelException reason) { }
    }
}
