// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** A run failed. Its journal shows what happened up to that point. */
public class AgentException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String runId;

    public AgentException(RunId run, String message, Throwable cause) {
        super(message, cause);
        this.runId = run.value();
    }

    public RunId run() {
        return new RunId(runId);
    }
}
