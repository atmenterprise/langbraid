// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** Describes the run in progress. */
public interface RunContext {

    RunId runId();

    String agentName();

    /** Cancelled when the run must stop, whether by request or because of a limit. */
    Cancellation cancellation();

    /**
     * Who the run works for, or null if the application didn't say. It stays the same when
     * someone else resumes the run, and the agents and graphs that the run calls share it.
     */
    default String user() {
        return null;
    }

    /** The customer or organisation the run works for, or null. It is kept like {@link #user}. */
    default String tenant() {
        return null;
    }
}
