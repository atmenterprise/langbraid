// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** Thrown by {@code Agent.call} when a run stops without an answer. */
public final class IncompleteRunException extends AgentException {

    private static final long serialVersionUID = 1L;

    private final transient RunResult<?> result;

    public IncompleteRunException(RunResult<?> result) {
        super(result.run(), "The run ended without an answer: " + result, null);
        this.result = result;
    }

    public RunResult<?> result() {
        return result;
    }
}
