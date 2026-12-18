// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** Observes one model call, including its retries. */
public interface ModelCallObservation {

    ModelCallObservation NONE = new ModelCallObservation() { };

    /** The first partial output arrived. Called at most once. */
    default void firstOutput() {}

    default void attemptFailed(ModelException failure) {}

    /**
     * @param response the response, or null if the call failed
     * @param failure why it failed, or null
     */
    default void ended(ChatResponse response, Throwable failure) {}
}
