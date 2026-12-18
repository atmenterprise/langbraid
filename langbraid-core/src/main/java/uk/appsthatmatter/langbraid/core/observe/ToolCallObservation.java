// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/** Observes one tool call. */
public interface ToolCallObservation {

    ToolCallObservation NONE = new ToolCallObservation() { };

    /** Undoes {@link #makeCurrent}. */
    @FunctionalInterface
    interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Makes this call the current one on the tool's thread while the tool runs, so that
     * instrumentation inside the tool is attributed to it.
     */
    default Scope makeCurrent() {
        return () -> { };
    }

    /**
     * @param output what the tool returned, or null if it failed
     * @param failure why it failed, or null
     */
    default void ended(ToolOutput output, Throwable failure) {}
}
