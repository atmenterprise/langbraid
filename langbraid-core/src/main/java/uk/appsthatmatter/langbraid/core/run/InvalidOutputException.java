// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** The model's answer did not match the output type, even after any repairs. */
public final class InvalidOutputException extends AgentException {

    private static final long serialVersionUID = 1L;

    private final String rawOutput;

    public InvalidOutputException(RunId run, String message, String rawOutput) {
        super(run, message, null);
        this.rawOutput = rawOutput;
    }

    /** Exactly what the model returned. */
    public String rawOutput() {
        return rawOutput;
    }
}
