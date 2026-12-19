// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** Observes one run segment. */
public interface RunObservation {

    RunObservation NONE = new RunObservation() { };

    /** This segment's trace, or null. It is saved in the run record. */
    default TraceRef trace() {
        return null;
    }

    default ModelCallObservation modelCallStarted(
            String callId, ModelInfo model, ChatRequest request) {
        return ModelCallObservation.NONE;
    }

    default ToolCallObservation toolCallStarted(
            String callId, Part.ToolCall call, ToolEffect effect) {
        return ToolCallObservation.NONE;
    }

    /**
     * @param failure why the run failed, or null
     */
    default void segmentEnded(RunStatus status, Usage usage, Throwable failure) {}
}
