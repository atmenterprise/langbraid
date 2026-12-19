// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.observe.Segment;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/** Calls observers so that their failures are logged and never affect a run. */
final class Observed {

    private static final Logger LOG = LoggerFactory.getLogger(Observed.class);

    private Observed() {}

    static RunObservation segment(RunObserver observer, Segment segment) {
        RunObservation observation = get(() -> observer.segmentStarted(segment));
        return observation == null ? RunObservation.NONE : new Run(observation);
    }

    /** Returns the observer's own object, which a nested run's observer may need. */
    static ToolCallObservation unwrap(ToolCallObservation observation) {
        return observation instanceof ToolCall wrapper ? wrapper.inner() : observation;
    }

    private static <T> T get(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            LOG.warn("A run observer failed. The run continues.", e);
            return null;
        }
    }

    private static void run(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            LOG.warn("A run observer failed. The run continues.", e);
        }
    }

    private record Run(RunObservation inner) implements RunObservation {

        @Override
        public TraceRef trace() {
            return get(inner::trace);
        }

        @Override
        public ModelCallObservation modelCallStarted(
                String callId, ModelInfo model, ChatRequest request) {
            ModelCallObservation call = get(() -> inner.modelCallStarted(callId, model, request));
            return call == null ? ModelCallObservation.NONE : new ModelCall(call);
        }

        @Override
        public ToolCallObservation toolCallStarted(
                String callId, Part.ToolCall call, ToolEffect effect) {
            ToolCallObservation tool = get(() -> inner.toolCallStarted(callId, call, effect));
            return tool == null ? ToolCallObservation.NONE : new ToolCall(tool);
        }

        @Override
        public void segmentEnded(RunStatus status, Usage usage, Throwable failure) {
            run(() -> inner.segmentEnded(status, usage, failure));
        }
    }

    private record ModelCall(ModelCallObservation inner) implements ModelCallObservation {

        @Override
        public void firstOutput() {
            run(inner::firstOutput);
        }

        @Override
        public void attemptFailed(ModelException failure) {
            run(() -> inner.attemptFailed(failure));
        }

        @Override
        public void ended(ChatResponse response, Throwable failure) {
            run(() -> inner.ended(response, failure));
        }
    }

    /** Also keeps the observation, so that a nested run can find its parent. */
    record ToolCall(ToolCallObservation inner) implements ToolCallObservation {

        @Override
        public Scope makeCurrent() {
            Scope scope = get(inner::makeCurrent);
            return scope == null ? () -> { } : () -> run(scope::close);
        }

        @Override
        public void ended(ToolOutput output, Throwable failure) {
            run(() -> inner.ended(output, failure));
        }
    }
}
