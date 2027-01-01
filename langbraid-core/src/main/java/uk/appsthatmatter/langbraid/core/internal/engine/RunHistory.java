// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** What a run's journal says has happened so far, as needed to resume it. */
final class RunHistory {

    private final RunId id;
    private final List<Message> messages = new ArrayList<>();
    private final List<TraceRef> traces = new ArrayList<>();
    /** The tool calls of the latest model response, by the model's ID for each call. */
    private final Map<String, ToolCallState> turn = new LinkedHashMap<>();
    private final Map<String, ToolCallState> byCallId = new HashMap<>();
    private JournalEvent.RunStarted started;
    private String fingerprint;
    /** The model of the latest call, and of the first answered since the agent last changed. */
    private ModelInfo called;
    private ModelInfo firstAnswered;
    private long size;
    private int lastCallNumber;
    private int modelCalls;
    private Usage usage = Usage.NONE;
    private long cost;
    private List<String> causes = List.of();
    private String responseCallId;
    private ChatResponse response;
    private JournalEvent last;
    /** By the call that saved each, in order. */
    private final Map<String, SavedResults.Saved> savedResults = new LinkedHashMap<>();
    private int sentMessages;
    private boolean attempted;
    private ChatRequest changedRequest;
    private ContextAssembler.Reported reported;
    private JournalEvent.ContextAssembled unanswered;

    private RunHistory(RunId id) {
        this.id = id;
    }

    /**
     * @throws IllegalArgumentException if the store doesn't have the run, or it is not an agent's
     */
    static RunHistory read(RunStore store, RunId id) {
        List<JournalEntry> journal = store.read(id);
        if (journal.isEmpty()) {
            throw new IllegalArgumentException("Unknown run " + id);
        }
        return of(store, id, journal);
    }

    /**
     * Reads a journal that is already loaded and not empty.
     *
     * @throws IllegalArgumentException if it is not an agent's
     */
    static RunHistory of(RunStore store, RunId id, List<JournalEntry> journal) {
        if (journal.getFirst().endsRun()) {
            throw new IllegalArgumentException("Run " + id + " never started. Its conversation"
                    + " has gone on without it.");
        }
        if (!(JournalCodec.decode(journal.getFirst()) instanceof JournalEvent.RunStarted)) {
            throw new IllegalArgumentException("Run " + id + " is not an agent's run");
        }
        RunHistory history = new RunHistory(id);
        for (JournalEntry entry : journal) {
            history.add(store, JournalCodec.decode(entry));
        }
        history.size = journal.size();
        return history;
    }

    private void add(RunStore store, JournalEvent event) {
        last = event;
        switch (event) {
            case JournalEvent.RunStarted e -> {
                started = e;
                fingerprint = e.fingerprint();
                messages.add(e.input());
            }
            case JournalEvent.RunResumed e -> {
                fingerprint = e.fingerprint();
                if (e.changedTo() != null) {
                    firstAnswered = null;
                    reported = null;
                    unanswered = null;
                }
            }
            case JournalEvent.MessageAdded e -> {
                messages.add(e.message());
                List<String> requested = turn.values().stream().map(ToolCallState::callId).toList();
                causes = requested.isEmpty() ? List.of(responseCallId) : requested;
                turn.clear();
                response = null;
                unanswered = null;
            }
            case JournalEvent.ModelCallStarted e -> {
                count(e.callId());
                called = new ModelInfo(e.provider(), e.model(), Set.of());
                sentMessages = e.messageCount();
                attempted = false;
                changedRequest = null;
                unanswered = null;
            }
            case JournalEvent.ContextAssembled e -> unanswered = e;
            case JournalEvent.ModelAttemptStarted e -> {
                modelCalls++;
                attempted = true;
                changedRequest = e.changedRequest();
            }
            case JournalEvent.ModelCallFinished e -> {
                firstAnswered = firstAnswered == null ? called : firstAnswered;
                messages.add(e.response().message());
                usage = usage.plus(e.response().usage());
                if (e.cost() != null) {
                    cost += RunControl.micros(e.cost().amount());
                }
                turn.clear();
                responseCallId = e.callId();
                response = e.response();
                reported = ContextAssembler.reported(sentMessages,
                        e.response().usage().inputTokens(), attempted, changedRequest);
                unanswered = null;
            }
            case JournalEvent.ToolRequested e -> {
                count(e.callId());
                ToolCallState state = new ToolCallState(e.callId(), e.call(), e.effect());
                turn.put(e.call().id(), state);
                byCallId.put(e.callId(), state);
            }
            case JournalEvent.ToolStarted e -> state(e.callId()).started(e.argumentsJson());
            case JournalEvent.AgentCalled e -> {
                ToolCallState state = state(e.callId());
                if (state != null) {
                    state.childStarted(e.childRunId());
                }
                addChild(store, new RunId(e.childRunId()));
            }
            case JournalEvent.ToolFinished e -> {
                ToolCallState state = state(e.callId());
                state.finished(e.output());
                if (e.content() != null) {
                    savedResults.put(e.callId(),
                            new SavedResults.Saved(id, state.call().name(), e.content()));
                }
            }
            case JournalEvent.DecisionRequested e -> state(e.callId()).awaiting(e.reason());
            case JournalEvent.DecisionMade e -> state(e.callId()).decided(e);
            case JournalEvent.TraceRecorded e -> traces.add(new TraceRef(e.traceId(), e.spanId()));
            case JournalEvent.ModelAttemptFailed e -> { }
            case JournalEvent.ModelFallback e -> { }
            case JournalEvent.RunPaused e -> { }
            case JournalEvent.RunFinished e -> { }
            // Graph runs have their own history.
            case JournalEvent.GraphStarted e -> { }
            case JournalEvent.StepRequested e -> { }
            case JournalEvent.StepStarted e -> { }
            case JournalEvent.StepFinished e -> { }
            case JournalEvent.StepFailed e -> { }
        }
    }

    /** Includes what the runs it called used, so that they share its limits. */
    private void addChild(RunStore store, RunId child) {
        List<JournalEntry> journal = store.read(child);
        if (journal.isEmpty()) {
            return;
        }
        if (JournalCodec.decode(journal.getFirst()) instanceof JournalEvent.GraphStarted) {
            // A graph used as a tool.
            GraphHistory graph = GraphHistory.of(store, child, journal);
            modelCalls += graph.modelCalls();
            usage = usage.plus(graph.usage());
            cost += graph.cost();
            return;
        }
        RunHistory history = new RunHistory(child);
        journal.forEach(entry -> history.add(store, JournalCodec.decode(entry)));
        modelCalls += history.modelCalls;
        usage = usage.plus(history.usage);
        cost += history.cost;
    }

    private void count(String callId) {
        int number = Integer.parseInt(callId.substring(callId.lastIndexOf('/') + 1));
        lastCallNumber = Math.max(lastCallNumber, number);
    }

    private ToolCallState state(String callId) {
        return byCallId.get(callId);
    }

    RunId id() {
        return id;
    }

    JournalEvent.RunStarted started() {
        return started;
    }

    /** The agent's fingerprint when the run last started or resumed. */
    String fingerprint() {
        return fingerprint;
    }

    /**
     * The model that the run's own responses were asked of, or null if there are none since the
     * agent last changed.
     */
    ModelInfo model() {
        return firstAnswered;
    }

    /** The large results that the run saved, by call ID. */
    Map<String, SavedResults.Saved> savedResults() {
        return savedResults;
    }

    /**
     * What the provider said about the latest answered call, if the next call goes to the same
     * model, otherwise null.
     */
    ContextAssembler.Reported reported(ModelInfo next) {
        return isLastCalled(next) ? reported : null;
    }

    /**
     * What was decided for a call that started and wasn't answered, if the next call goes to the
     * same model, otherwise null.
     */
    JournalEvent.ContextAssembled unanswered(ModelInfo next) {
        return isLastCalled(next) ? unanswered : null;
    }

    private boolean isLastCalled(ModelInfo model) {
        return called != null && called.provider().equals(model.provider())
                && called.model().equals(model.model());
    }

    List<Message> messages() {
        return List.copyOf(messages);
    }

    List<TraceRef> traces() {
        return List.copyOf(traces);
    }

    /** How many entries the journal has, which is the sequence number of the next. */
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

    /** Millionths of the prices' currency, including what the runs it called spent. */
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

    /** What led to the next model call, if the run is between model calls. */
    List<String> causes() {
        return causes;
    }

    /** The latest model response, or null if something was added to the conversation since. */
    ChatResponse response() {
        return response;
    }

    String responseCallId() {
        return responseCallId;
    }

    /** The state of each tool call that was requested for the latest response. */
    Map<String, ToolCallState> turn() {
        return Map.copyOf(turn);
    }

    /** The calls of this run waiting for a decision, without those of the runs it called. */
    List<PendingDecision> pending() {
        return turn.values().stream()
                .filter(ToolCallState::isAwaiting)
                .map(state -> state.pending(started.agentName()))
                .toList();
    }

    /**
     * The calls waiting for a decision, in this run and in the paused runs its unfinished tool
     * calls started, such as agents used as tools.
     */
    List<PendingDecision> pending(RunStore store) {
        List<PendingDecision> pending = new ArrayList<>();
        for (ToolCallState state : turn.values()) {
            if (state.isAwaiting()) {
                pending.add(state.pending(started.agentName()));
            } else if (state.output() == null && state.childRunId() != null) {
                pending.addAll(pendingIn(store, new RunId(state.childRunId())));
            }
        }
        return pending;
    }

    /** The calls a run is waiting for, including those of the runs it called. */
    static List<PendingDecision> pendingIn(RunStore store, RunId id) {
        List<JournalEntry> journal = store.read(id);
        if (journal.isEmpty()) {
            return List.of();
        }
        JournalEvent first = JournalCodec.decode(journal.getFirst());
        if (first instanceof JournalEvent.GraphStarted) {
            return GraphRun.pendingIn(store, GraphHistory.of(store, id, journal));
        }
        if (!(first instanceof JournalEvent.RunStarted)) {
            return List.of();
        }
        RunHistory history = of(store, id, journal);
        return history.isPaused() ? history.pending(store) : List.of();
    }
}
