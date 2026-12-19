// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** What is known about one visit to a graph node. Only the flow that visits it changes it. */
final class StepState {

    private final String callId;
    private final String node;
    private final ToolEffect effect;
    private final String requestedStateJson;
    private String startedStateJson;
    private String childRunId;
    private PendingDecision.Reason awaiting;
    private JournalEvent.DecisionMade decision;
    private JournalEvent.StepFinished finished;

    StepState(String callId, String node, ToolEffect effect, String requestedStateJson) {
        this.callId = callId;
        this.node = node;
        this.effect = effect;
        this.requestedStateJson = requestedStateJson;
    }

    void started(String stateJson) {
        startedStateJson = stateJson;
        // A decision allows one start. If it starts again, it needs a new decision.
        awaiting = null;
        decision = null;
    }

    void childStarted(String runId) {
        childRunId = runId;
    }

    void awaiting(PendingDecision.Reason reason) {
        awaiting = reason;
        decision = null;
    }

    void decided(JournalEvent.DecisionMade value) {
        decision = value;
    }

    void finished(JournalEvent.StepFinished value) {
        finished = value;
    }

    String callId() {
        return callId;
    }

    String node() {
        return node;
    }

    ToolEffect effect() {
        return effect;
    }

    /** The state the step last started with, or null if it never started. */
    String startedStateJson() {
        return startedStateJson;
    }

    /** The state the step would receive now, without a new decision. */
    String stateJson() {
        return startedStateJson != null ? startedStateJson : requestedStateJson;
    }

    /** The agent's run, for an agent node that has started one, otherwise null. */
    String childRunId() {
        return childRunId;
    }

    /** Why a decision was requested since the step last started, or null. */
    PendingDecision.Reason requestedReason() {
        return awaiting;
    }

    /** The decision that applies to the next start, or null. */
    JournalEvent.DecisionMade decision() {
        return decision;
    }

    /** How the step finished, or null. */
    JournalEvent.StepFinished finished() {
        return finished;
    }

    boolean isAwaiting() {
        return finished == null && awaiting != null && decision == null;
    }

    PendingDecision pending(String askedBy) {
        return new PendingDecision(callId, node, stateJson(), awaiting, askedBy);
    }

    /** What leads to the step after this one. */
    List<String> causesOfNext() {
        return finished.branchEnds() != null ? finished.branchEnds() : List.of(callId);
    }
}
