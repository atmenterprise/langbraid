// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/** What is known about one tool call of the latest model response. */
final class ToolCallState {

    private final String callId;
    private final Part.ToolCall call;
    private final ToolEffect effect;
    private String startedArgumentsJson;
    private ToolOutput output;
    private PendingDecision.Reason awaiting;
    private JournalEvent.DecisionMade decision;
    private String childRunId;

    ToolCallState(String callId, Part.ToolCall call, ToolEffect effect) {
        this.callId = callId;
        this.call = call;
        this.effect = effect;
    }

    void started(String argumentsJson) {
        startedArgumentsJson = argumentsJson;
        // A decision allows one start. If it starts again, it needs a new decision.
        awaiting = null;
        decision = null;
    }

    /** The call started another run, such as an agent used as a tool. */
    void childStarted(String runId) {
        childRunId = runId;
    }

    void finished(ToolOutput value) {
        output = value;
    }

    void awaiting(PendingDecision.Reason reason) {
        awaiting = reason;
        decision = null;
    }

    void decided(JournalEvent.DecisionMade value) {
        decision = value;
    }

    String callId() {
        return callId;
    }

    Part.ToolCall call() {
        return call;
    }

    ToolEffect effect() {
        return effect;
    }

    /** The arguments the tool received when it last started, or null if it never started. */
    String startedArgumentsJson() {
        return startedArgumentsJson;
    }

    /** The run this call started most recently, or null. */
    String childRunId() {
        return childRunId;
    }

    /** The result, or null if the call hasn't finished. */
    ToolOutput output() {
        return output;
    }

    /** Why a decision was requested since the call last started, or null. */
    PendingDecision.Reason requestedReason() {
        return awaiting;
    }

    /** The decision that applies to the next start, or null. */
    JournalEvent.DecisionMade decision() {
        return decision;
    }

    boolean isAwaiting() {
        return output == null && awaiting != null && decision == null;
    }

    PendingDecision pending(String askedBy) {
        String arguments = startedArgumentsJson != null
                ? startedArgumentsJson
                : call.argumentsJson();
        return new PendingDecision(callId, call.name(), arguments, awaiting, askedBy);
    }
}
