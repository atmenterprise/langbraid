// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Everything that belongs to one run in progress. */
final class RunScope implements RunContext {

    private final RunId id;
    private final String agentName;
    private final Identity identity;
    private final CallScope caller;
    private final RunControl control;
    private final RunJournal journal;
    private final RunEvents events;
    private final RunObserver observer;
    private final AtomicInteger calls;
    private final Map<String, ToolCallObservation> toolObservations = new ConcurrentHashMap<>();
    private volatile RunObservation observation = RunObservation.NONE;
    private Map<String, String> childRuns = Map.of();
    private final Map<String, List<Decision>> childDecisions = new ConcurrentHashMap<>();
    private boolean allowChangedAgent;
    private SavedResults results;
    private LoadedSkills skills = new LoadedSkills(null);
    private final ChosenTools chosenTools = new ChosenTools();

    private RunScope(
            RunId id,
            String agentName,
            Identity identity,
            CallScope caller,
            RunControl control,
            RunJournal journal,
            EventSink sink,
            RunObserver observer,
            int callsSoFar) {
        this.id = id;
        this.agentName = agentName;
        this.identity = identity;
        this.caller = caller;
        this.control = control;
        this.journal = journal;
        this.events = new RunEvents(sink, id, caller == null ? null : caller.callId());
        this.observer = observer;
        this.calls = new AtomicInteger(callsSoFar);
    }

    static RunScope root(
            RunId id, String agentName, Identity identity, RunControl control, RunStore store,
            EventSink sink, RunObserver observer) {
        return new RunScope(id, agentName, identity, null, control,
                new RunJournal(store, id, 0), sink, observer, 0);
    }

    /** Continues a run from where its journal ends. */
    static RunScope resumed(
            RunHistory history, String agentName, RunControl control, RunStore store,
            EventSink sink, RunObserver observer) {
        return resumed(history.id(), history.size(), history.lastCallNumber(), agentName,
                Identity.of(history.started()), control, store, sink, observer);
    }

    /**
     * Continues a run from where its journal ends.
     *
     * @param size how many entries the journal has
     * @param lastCallNumber the highest call number the journal uses
     * @param identity who the run works for, from its journal
     */
    static RunScope resumed(
            RunId id, long size, int lastCallNumber, String agentName, Identity identity,
            RunControl control, RunStore store, EventSink sink, RunObserver observer) {
        return new RunScope(id, agentName, identity, null, control,
                new RunJournal(store, id, size), sink, observer, lastCallNumber);
    }

    /** Continues a run that a call of this one started, from where its journal ends. */
    static RunScope nestedResumed(
            RunHistory history, String agentName, RunControl control, CallScope caller) {
        return nestedResumed(history.id(), history.size(), history.lastCallNumber(), agentName,
                Identity.of(history.started()), control, caller);
    }

    /** Continues a run that a call of this one started, from where its journal ends. */
    static RunScope nestedResumed(RunId id, long size, int lastCallNumber, String name,
            Identity identity, RunControl control, CallScope caller) {
        RunScope parent = caller.run();
        return new RunScope(id, name, identity, caller, control,
                new RunJournal(parent.journal.store(), id, size), parent.events.sink(),
                parent.observer, lastCallNumber);
    }

    /**
     * A run started by a tool call. It shares the calling run's user, tenant, store, event
     * stream and observer.
     */
    static RunScope nested(String agentName, RunControl control, CallScope caller) {
        RunScope parent = caller.run();
        RunId id = RunId.random();
        return new RunScope(id, agentName, parent.identity, caller, control,
                new RunJournal(parent.journal.store(), id, 0), parent.events.sink(),
                parent.observer, 0);
    }

    @Override
    public RunId runId() {
        return id;
    }

    @Override
    public String agentName() {
        return agentName;
    }

    @Override
    public Cancellation cancellation() {
        return control.cancellation();
    }

    @Override
    public String user() {
        return identity.user();
    }

    @Override
    public String tenant() {
        return identity.tenant();
    }

    /** The tool call that started this run, or null. */
    CallScope caller() {
        return caller;
    }

    RunControl control() {
        return control;
    }

    RunJournal journal() {
        return journal;
    }

    RunEvents events() {
        return events;
    }

    RunObserver observer() {
        return observer;
    }

    RunObservation observation() {
        return observation;
    }

    void observe(RunObservation value) {
        observation = value;
    }

    /** The large tool results that an agent's run can read. A graph's run has none. */
    SavedResults results() {
        return results;
    }

    void keepResults(SavedResults value) {
        results = value;
    }

    /** The skills that an agent's run has loaded. A graph's run has none. */
    LoadedSkills skills() {
        return skills;
    }

    void keepSkills(LoadedSkills value) {
        skills = value;
    }

    /** The tools that an agent's run chose. A graph's run has none. */
    ChosenTools chosenTools() {
        return chosenTools;
    }

    /** What opens a segment: its first event, then its trace if it has one. More can be added. */
    List<JournalEvent> opening(JournalEvent first) {
        List<JournalEvent> events = new ArrayList<>();
        events.add(first);
        TraceRef trace = observation.trace();
        if (trace != null) {
            events.add(new JournalEvent.TraceRecorded(trace.traceId(), trace.spanId()));
        }
        return events;
    }

    /** Remembers a tool call's observation while it runs, so that a nested run can find it. */
    void toolCallObserved(String callId, ToolCallObservation value) {
        toolObservations.put(callId, value);
    }

    void toolCallEnded(String callId) {
        toolObservations.remove(callId);
    }

    ToolCallObservation toolObservation(String callId) {
        return toolObservations.getOrDefault(callId, ToolCallObservation.NONE);
    }

    /**
     * Prepares a resumed segment to resume the runs its unfinished tool calls started.
     *
     * @param runs the run each call started, by call ID
     * @param decisions the decisions for those runs and the runs below them, by run ID
     * @param allowChanged whether those runs may resume with a changed agent
     */
    void resumeChildren(
            Map<String, String> runs, Map<String, List<Decision>> decisions,
            boolean allowChanged) {
        childRuns = Map.copyOf(runs);
        childDecisions.putAll(decisions);
        allowChangedAgent = allowChanged;
    }

    /** The run that a call started in an earlier segment, or null. */
    String childRunOf(String callId) {
        return childRuns.get(callId);
    }

    /** Hands over the decisions for a run that a call started, once. */
    List<Decision> takeChildDecisions(String runId) {
        List<Decision> decisions = childDecisions.remove(runId);
        return decisions == null ? List.of() : decisions;
    }

    boolean allowsChangedAgent() {
        return allowChangedAgent;
    }

    CallScope newCall() {
        return call(id + "/" + calls.incrementAndGet());
    }

    /** The highest call number used so far. */
    int lastCallNumber() {
        return calls.get();
    }

    /** A call that the journal already has. */
    CallScope call(String callId) {
        return new CallScope(this, callId);
    }
}
