// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.approval;

import java.util.Objects;

/**
 * A tool call that is waiting for a person to decide what happens to it.
 *
 * <p>The call may belong to a run that the run being resumed started, such as an agent used as a
 * tool. Its decision is passed to that run when the run being resumed continues.
 *
 * @param argumentsJson the arguments the tool would receive
 * @param askedBy the name of the agent or graph whose run made the call, or null if not known
 */
public record PendingDecision(
        String callId, String toolName, String argumentsJson, Reason reason, String askedBy) {

    /** Why a decision is needed. */
    public enum Reason {
        /** The agent requires approval for this tool. */
        APPROVAL_REQUIRED,
        /**
         * The run stopped while this tool was running, or the tool timed out or lost its answer,
         * so nobody knows whether its effect happened. Approve to run it again, or reject to
         * tell the model it didn't finish.
         */
        OUTCOME_UNKNOWN
    }

    public PendingDecision {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(argumentsJson, "argumentsJson");
        Objects.requireNonNull(reason, "reason");
    }

    /** A call made by an agent or graph that isn't known. */
    public PendingDecision(String callId, String toolName, String argumentsJson, Reason reason) {
        this(callId, toolName, argumentsJson, reason, null);
    }

    /** Lets the tool run with these arguments. */
    public Decision approve(String decidedBy) {
        return new Decision(callId, Decision.Outcome.APPROVED, decidedBy, null, null);
    }

    /** Stops the tool from running. The reason is sent to the model. */
    public Decision reject(String decidedBy, String reason) {
        return new Decision(callId, Decision.Outcome.REJECTED, decidedBy,
                Objects.requireNonNull(reason, "reason"), null);
    }

    /** Runs the tool with different arguments, which must match its input schema. */
    public Decision replaceArguments(String decidedBy, String replacementJson) {
        return new Decision(callId, Decision.Outcome.ARGUMENTS_REPLACED, decidedBy, null,
                Objects.requireNonNull(replacementJson, "replacementJson"));
    }
}
