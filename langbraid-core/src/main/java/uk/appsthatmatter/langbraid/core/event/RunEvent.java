// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.event;

import java.time.Instant;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Something that happened during a run.
 *
 * <p>New events may be added, so always handle unknown ones, for example with a {@code default}
 * branch. Events from agents called as tools arrive in the same stream under their own run ID.
 */
public interface RunEvent {

    Header header();

    default RunId runId() {
        return header().runId();
    }

    /** The call this event is about, or null if it is about the whole run. */
    default String callId() {
        return header().callId();
    }

    /** The call that contains this one, or null. It can belong to the run that called this one. */
    default String parentCallId() {
        return header().parentCallId();
    }

    /**
     * Details common to all events.
     *
     * @param sequence starts at 0 when a run starts or resumes, and increases by one for each
     *     event of that run
     */
    record Header(
            RunId runId, long sequence, Instant at, String callId, String parentCallId) {}

    /**
     * The run started, or resumed after a pause or crash.
     *
     * @param agentName the agent's name, or the graph's for a graph run
     */
    record RunStarted(Header header, String agentName, boolean resumed) implements RunEvent {}

    /** Provisional text. It is final once {@link MessageCompleted} arrives for the same call. */
    record TextDelta(Header header, String text) implements RunEvent {}

    /** Part of the model's own account of its reasoning. */
    record ReasoningDelta(Header header, String text) implements RunEvent {}

    /** Discard everything streamed so far for this call. */
    record AttemptDiscarded(Header header) implements RunEvent {}

    /** The model's message is complete and is at this position in the conversation. */
    record MessageCompleted(Header header, int messageIndex) implements RunEvent {}

    /** A tool is about to run. Not sent if the call is rejected or an interceptor answers it. */
    record ToolStarted(Header header, String toolName) implements RunEvent {}

    record ToolFinished(Header header, String toolName, ToolStatus status) implements RunEvent {}

    /** A tool call is waiting for a person. The run pauses once the other tools have finished. */
    record DecisionRequested(Header header, PendingDecision pending) implements RunEvent {}

    record RunFinished(Header header, RunStatus status) implements RunEvent {}

    /** A graph step is about to run. Not sent if a person rejects it. */
    record StepStarted(Header header, String node) implements RunEvent {}

    /**
     * A graph step returned a new state.
     *
     * @param next the node the graph goes to next, or {@code Graph.END}
     */
    record StepFinished(Header header, String node, String next) implements RunEvent {}

    /** How a run, or one segment of it, ended. */
    enum RunStatus { COMPLETED, AWAITING_DECISION, LIMIT_REACHED, CANCELLED, FAILED }

    /** How a tool call ended. */
    enum ToolStatus { SUCCEEDED, FAILED, REJECTED }
}
