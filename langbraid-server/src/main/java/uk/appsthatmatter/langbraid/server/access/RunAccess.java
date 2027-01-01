// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

/**
 * Decides what each user may do. By default, any authenticated user may start a run, and only
 * the user who started a run may read, resume, approve or cancel it.
 *
 * <p>A user who may not read a run gets the same answer as for a run that doesn't exist, so they
 * can't learn which runs there are. A user who may read a run but not act on it is refused.
 *
 * <p>A server asks the methods that take a {@link Caller}. They refuse a run of another tenant, and
 * ask the method of the same name that takes a user about any other. So most applications only
 * replace those that take a user, and tenants stay apart whatever these answer.
 *
 * <p>A conversation always belongs to the user who started it, and nobody else can reach it.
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

    /** Whether the caller may start runs of the agent or graph called {@code target}. */
    default boolean canStart(Caller caller, String target) {
        return canStart(caller.user(), target);
    }

    /** Whether the caller may see the run. */
    default boolean canRead(Caller caller, RunInfo run) {
        return caller.sharesTenantOf(run) && canRead(caller.user(), run);
    }

    /** Whether the caller may decide on the calls that the run waits for. */
    default boolean canDecide(Caller caller, RunInfo run) {
        return caller.sharesTenantOf(run) && canDecide(caller.user(), run);
    }

    /** Whether the caller may continue the run after the server stopped while it ran. */
    default boolean canResume(Caller caller, RunInfo run) {
        return caller.sharesTenantOf(run) && canResume(caller.user(), run);
    }

    /** Whether the caller may cancel the run. */
    default boolean canCancel(Caller caller, RunInfo run) {
        return caller.sharesTenantOf(run) && canCancel(caller.user(), run);
    }

    /**
     * Whether the caller may delete the run, as part of its conversation. By default its owner
     * may. An application that has to keep its runs returns false.
     */
    default boolean canDelete(Caller caller, RunInfo run) {
        return caller.owns(run);
    }
}
