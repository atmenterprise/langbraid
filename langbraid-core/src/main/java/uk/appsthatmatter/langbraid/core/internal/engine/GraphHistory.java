// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** What a graph run's journal says has happened so far, as needed to resume it. */
final class GraphHistory {

    private final RunId id;
    /** By path, so that a resumed run finds each step where it visits it again. */
    private final Map<String, StepState> steps = new LinkedHashMap<>();
    private final Map<String, StepState> byCallId = new HashMap<>();
    private final List<TraceRef> traces = new ArrayList<>();
    private JournalEvent.GraphStarted started;
    private String fingerprint;
    private long size;
    private int lastCallNumber;
    private int modelCalls;
    private Usage usage = Usage.NONE;
    private long cost;
    private JournalEvent last;

    private GraphHistory(RunId id) {
        this.id = id;
    }

    /**
     * @throws IllegalArgumentException if the store doesn't have the run, or it is not a graph's
     */
    static GraphHistory read(RunStore store, RunId id) {
        List<JournalEntry> journal = store.read(id);
        if (journal.isEmpty()) {
            throw new IllegalArgumentException("Unknown run " + id);
        }
        return of(store, id, journal);
    }

    /**
     * Reads a journal that is already loaded and not empty.
     *
     * @throws IllegalArgumentException if it is not a graph's
     */
    static GraphHistory of(RunStore store, RunId id, List<JournalEntry> journal) {
        GraphHistory history = new GraphHistory(id);
        for (JournalEntry entry : journal) {
            history.add(store, JournalCodec.decode(entry));
        }
        if (history.started == null) {
            throw new IllegalArgumentException("Run " + id + " is not a graph's run");
        }
        history.size = journal.size();
        return history;
    }

    private void add(RunStore store, JournalEvent event) {
        last = event;
        switch (event) {
            case JournalEvent.GraphStarted e -> {
                started = e;
                fingerprint = e.fingerprint();
            }
            case JournalEvent.RunResumed e -> fingerprint = e.fingerprint();
            case JournalEvent.StepRequested e -> {
                count(e.callId());
                StepState state = new StepState(e.callId(), e.node(), e.effect(), e.stateJson());
                steps.put(e.path(), state);
                byCallId.put(e.callId(), state);
            }
            case JournalEvent.StepStarted e -> byCallId.get(e.callId()).started(e.stateJson());
            case JournalEvent.AgentCalled e -> {
                byCallId.get(e.callId()).childStarted(e.childRunId());
                addChild(store, new RunId(e.childRunId()));
            }
            case JournalEvent.StepFinished e -> byCallId.get(e.callId()).finished(e);
            case JournalEvent.DecisionRequested e -> byCallId.get(e.callId()).awaiting(e.reason());
            case JournalEvent.DecisionMade e -> byCallId.get(e.callId()).decided(e);
            case JournalEvent.SkillLoaded e -> { }
            case JournalEvent.ToolsAdded e -> { }
            case JournalEvent.ToolsSelected e -> { }
            case JournalEvent.TraceRecorded e -> traces.add(new TraceRef(e.traceId(), e.spanId()));
            default -> {
                // Pauses, failures and the end of the run need nothing more than the last event.
            }
        }
    }

    /** Includes what the agents it called used, so that they share its limits. */
    private void addChild(RunStore store, RunId child) {
        List<JournalEntry> journal = JournalCodec.readLatestSegment(store, child);
        if (journal.isEmpty()) {
            return;
        }
        RunHistory history = RunHistory.of(store, child, journal);
        modelCalls += history.modelCalls();
        usage = usage.plus(history.usage());
        cost += history.cost();
    }

    private void count(String callId) {
        int number = Integer.parseInt(callId.substring(callId.lastIndexOf('/') + 1));
        lastCallNumber = Math.max(lastCallNumber, number);
    }

    RunId id() {
        return id;
    }

    JournalEvent.GraphStarted started() {
        return started;
    }

    String fingerprint() {
        return fingerprint;
    }

    Map<String, StepState> steps() {
        return steps;
    }

    List<TraceRef> traces() {
        return List.copyOf(traces);
    }

    long size() {
        return size;
    }

    int lastCallNumber() {
        return lastCallNumber;
    }

    int modelCalls() {
        return modelCalls;
    }

    Usage usage() {
        return usage;
    }

    /** Millionths of the prices' currency, including what the agents it called spent. */
    long cost() {
        return cost;
    }

    /** How the run ended, or null if it hasn't. */
    JournalEvent.RunFinished finished() {
        return last instanceof JournalEvent.RunFinished finished ? finished : null;
    }

    boolean isPaused() {
        return last instanceof JournalEvent.RunPaused;
    }
}
