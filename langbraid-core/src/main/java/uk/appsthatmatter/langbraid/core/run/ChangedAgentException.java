// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/**
 * The agent's instructions, tools or output type have changed since the run started. Resuming
 * could confuse the model, so it is refused unless the application allows it.
 */
public class ChangedAgentException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public ChangedAgentException(RunId run) {
        super("The agent has changed since run " + run + " started. Allow a changed agent in the"
                + " run options to resume it anyway.");
    }
}
