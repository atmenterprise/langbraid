// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

/**
 * Decides what each user may do. By default, any authenticated user may start a run, and only
 * the user who started a run may read, resume, approve or cancel it.
 *
 * <p>A user who may not read a run gets the same answer as for a run that doesn't exist, so they
 * can't learn which runs there are. A user who may read a run but not act on it is refused.
 */
public interface RunAccess {

    /** Only the user who started a run may do anything with it. */
    RunAccess OWNER_ONLY = new RunAccess() { };

    /** Whether the user may start runs of the agent or graph called {@code target}. */
    default boolean canStart(String user, String target) {
        return true;
    }

    /** Whether the user may see the run: its status, events, decisions and record. */
    default boolean canRead(String user, RunInfo run) {
        return run.owner().equals(user);
    }

    /** Whether the user may decide on the calls that the run waits for. */
    default boolean canDecide(String user, RunInfo run) {
        return run.owner().equals(user);
    }

    /** Whether the user may continue the run after the server stopped while it ran. */
    default boolean canResume(String user, RunInfo run) {
        return run.owner().equals(user);
    }

    /** Whether the user may cancel the run. */
    default boolean canCancel(String user, RunInfo run) {
        return run.owner().equals(user);
    }
}
