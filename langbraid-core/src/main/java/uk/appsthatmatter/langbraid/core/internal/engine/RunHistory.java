// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * What a run's journal says has happened so far, as needed to resume it. It can be read from the
 * run's latest segment on, and is then the same as if the whole journal was read: whatever is
 * added here must also be in {@link JournalEvent.SegmentStarted}, or not matter after one.
 */
final class RunHistory {

    private final RunId id;
    private final List<Message> messages = new ArrayList<>();
    private final List<TraceRef> traces = new ArrayList<>();
    /** The tool calls of the latest model response, by the model's ID for each call. */
    private final Map<String, ToolCallState> turn = new LinkedHashMap<>();
    private final Map<String, ToolCallState> byCallId = new HashMap<>();
    private JournalEvent.RunOrigin started;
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
    /** What the latest segment started with, or null if the whole conversation is one. */
    private JournalEvent.SegmentStarted segment;
    private final List<SavedResults.Saved> carriedResults = new ArrayList<>();
    /** Whether the agent changed, and nothing was sent to the model since. */
    private boolean changed;
    /** The calls that summarise, of which the answers were not used yet. */
    private final Map<String, JournalEvent.Summarising> summarising = new LinkedHashMap<>();
    private final List<Summarised> summarised = new ArrayList<>();
    private ModelInfo summariser;
    private final Map<String, JournalEvent.LoadedSkill> skills = new TreeMap<>();
    private List<ToolSpec> firstTools = List.of();
    private final List<ToolAddition> laterTools = new ArrayList<>();
    /** The tools chosen since the latest segment started, which has the others. */
    private final List<String> chosenTools = new ArrayList<>();
    /** Whether the selector was asked for the next model call. */
    private boolean toolsChosen;

    /** A summarising call that was answered. */
    record Summarised(String callId, ChatRequest request, ChatResponse response) {}

    private RunHistory(RunId id) {
        this.id = id;
    }

    /**
     * @throws IllegalArgumentException if the store doesn't have the run, or it is not an agent's
     */
    static RunHistory read(RunStore store, RunId id) {
        List<JournalEntry> journal = JournalCodec.readLatestSegment(store, id);
        if (journal.isEmpty()) {
            throw new IllegalArgumentException("Unknown run " + id);
        }
        return of(store, id, journal);
    }

    /**
     * Reads a journal that is already loaded and not empty, in full or from its latest segment.
     *
     * @throws IllegalArgumentException if it is not an agent's
     */
    static RunHistory of(RunStore store, RunId id, List<JournalEntry> journal) {
        if (journal.getFirst().endsRun()) {
            throw new IllegalArgumentException("Run " + id + " never started. Its conversation"
                    + " has gone on without it.");
        }
        if (!isAgents(JournalCodec.decode(journal.getFirst()))) {
            throw new IllegalArgumentException("Run " + id + " is not an agent's run");
        }
        RunHistory history = new RunHistory(id);
        for (JournalEntry entry : journal) {
            history.add(store, JournalCodec.decode(entry));
        }
        history.size = journal.getLast().sequence() + 1;
        return history;
    }

    private static boolean isAgents(JournalEvent first) {
        return first instanceof JournalEvent.RunStarted
                || first instanceof JournalEvent.SegmentStarted;
    }

    private void add(RunStore store, JournalEvent event) {
        last = event;
        switch (event) {
            case JournalEvent.RunStarted e -> {
                started = JournalEvent.RunOrigin.of(e);
                fingerprint = e.fingerprint();
                messages.add(e.input());
                startWith(e.added());
            }
            case JournalEvent.RunResumed e -> {
                fingerprint = e.fingerprint();
                if (e.changedTo() != null) {
                    firstAnswered = null;
                    reported = null;
                    unanswered = null;
                    changed = true;
                    // The next call starts a segment, and there can be other tools to choose.
                    toolsChosen = false;
                    forgetSummaries();
                }
            }
            case JournalEvent.SegmentStarted e -> startSegment(e);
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
                if (e.summarising() != null) {
                    summarising.put(e.callId(), e.summarising());
                    summariser = new ModelInfo(e.provider(), e.model(), Set.of());
                    return;
                }
                called = new ModelInfo(e.provider(), e.model(), Set.of());
                sentMessages = e.messageCount();
                attempted = false;
                changedRequest = null;
                unanswered = null;
            }
            case JournalEvent.ContextAssembled e -> {
                if (!summarising.containsKey(e.callId())) {
                    unanswered = e;
                }
            }
            case JournalEvent.ModelAttemptStarted e -> {
                modelCalls++;
                if (summarising.containsKey(e.callId())) {
                    return;
                }
                attempted = true;
                changedRequest = e.changedRequest();
            }
            case JournalEvent.ModelCallFinished e -> {
                usage = usage.plus(e.response().usage());
                if (e.cost() != null) {
                    cost += RunControl.micros(e.cost().amount());
                }
                JournalEvent.Summarising summary = summarising.get(e.callId());
                if (summary != null) {
                    summarised.add(new Summarised(
                            e.callId(), summary.request(), e.response()));
                    return;
                }
                firstAnswered = firstAnswered == null ? called : firstAnswered;
                messages.add(e.response().message());
                // In a journal of 0.1.1 the model was sent the conversation as it was.
                changed = false;
                forgetSummaries();
                turn.clear();
                responseCallId = e.callId();
                response = e.response();
                reported = ContextAssembler.reported(sentMessages,
                        e.response().usage().inputTokens(), attempted, changedRequest);
                unanswered = null;
                toolsChosen = false;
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
            case JournalEvent.SkillLoaded e -> skills.put(e.skill().name(), e.skill());
            case JournalEvent.ToolsAdded e ->
                    laterTools.add(new ToolAddition(e.afterMessage(), e.tools()));
            case JournalEvent.ToolsSelected e -> {
                chosenTools.addAll(e.tools());
                // What the model searched for says nothing about the selector.
                toolsChosen |= e.callId() == null;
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

    /** Nothing that was read before this matters any more. */
    private void startSegment(JournalEvent.SegmentStarted e) {
        segment = e;
        started = e.run();
        fingerprint = e.fingerprint();
        changed = false;
        messages.clear();
        messages.addAll(e.messages().subList(e.earlier(), e.messages().size()));
        causes = e.causedBy();
        turn.clear();
        byCallId.clear();
        response = null;
        responseCallId = null;
        // The reports and the model only say how to go on with what was sent before.
        called = null;
        firstAnswered = null;
        reported = null;
        unanswered = null;
        forgetSummaries();
        lastCallNumber = e.lastCallNumber();
        modelCalls = e.modelCalls();
        usage = e.usage();
        cost = e.cost() == null ? 0 : RunControl.micros(e.cost().amount());
        savedResults.clear();
        carriedResults.clear();
        e.savedResults().forEach(saved -> carriedResults.add(SavedResults.Saved.of(saved)));
        traces.clear();
        traces.addAll(e.traces());
        startWith(e.added());
        // It is saved with a model call, for which the tools were chosen before.
        chosenTools.clear();
        toolsChosen = true;
    }

    private void startWith(JournalEvent.Added added) {
        skills.clear();
        laterTools.clear();
        firstTools = added == null ? List.of() : added.tools();
        if (added != null) {
            added.skills().forEach(skill -> skills.put(skill.name(), skill));
        }
    }

    private void forgetSummaries() {
        summarising.clear();
        summarised.clear();
    }

    /** Includes what the runs it called used, so that they share its limits. */
    private void addChild(RunStore store, RunId child) {
        List<JournalEntry> journal = JournalCodec.readLatestSegment(store, child);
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

    JournalEvent.RunOrigin started() {
        return started;
    }

    /** What the run's latest segment started with, or null if it never started a new one. */
    JournalEvent.SegmentStarted segment() {
        return segment;
    }

    /**
     * Whether the agent changed and the model wasn't sent anything since, so that the next call
     * has to start a new segment.
     */
    boolean changed() {
        return changed;
    }

    /**
     * The plan of a summary that isn't finished, or null. A plan for another model or budget is
     * of no use, because its calls or the summary might not fit.
     */
    JournalEvent.Summarising summarising(ModelInfo next, Long budget) {
        if (summarising.isEmpty() || !isSame(summariser, next)) {
            return null;
        }
        JournalEvent.Summarising plan = summarising.values().iterator().next();
        return budget != null && budget == plan.budget() ? plan : null;
    }

    /** The answers that such a summary has so far. */
    List<Summarised> summarised() {
        return List.copyOf(summarised);
    }

    /** The skills that were loaded, including by earlier turns, in alphabetical order. */
    List<JournalEvent.LoadedSkill> skills() {
        return List.copyOf(skills.values());
    }

    /** The added tools that the run, or its latest segment, started with. */
    List<ToolSpec> firstTools() {
        return firstTools;
    }

    /** The tools added since, by their position among {@link #messages}. */
    List<ToolAddition> laterTools() {
        return List.copyOf(laterTools);
    }

    /**
     * The tools that calls since the latest segment started, or kept by it, certainly had: those
     * that gave a result, wait for a decision, or started.
     */
    Set<String> usedTools() {
        Set<String> used = new TreeSet<>(EarlierTurns.toolsUsedIn(messages));
        for (ToolCallState state : turn.values()) {
            if (state.isAwaiting() || state.decision() != null
                    || state.startedArgumentsJson() != null || state.childRunId() != null) {
                used.add(state.call().name());
            }
        }
        return used;
    }

    /** The tools chosen since the latest segment started, which may not be added yet. */
    List<String> chosenTools() {
        return List.copyOf(chosenTools);
    }

    /** Whether the tools for the next model call are chosen, so that nothing is asked again. */
    boolean toolsChosen() {
        return toolsChosen;
    }

    /** The large results that the latest segment started with, which can be of earlier turns. */
    List<SavedResults.Saved> carriedResults() {
        return List.copyOf(carriedResults);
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

    /** The large results that the run saved since its latest segment started, by call ID. */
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
        return called != null && isSame(called, model);
    }

    private static boolean isSame(ModelInfo one, ModelInfo other) {
        return one.provider().equals(other.provider()) && one.model().equals(other.model());
    }

    /** The run's own messages since its latest segment started. */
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
        List<JournalEntry> journal = JournalCodec.readLatestSegment(store, id);
        if (journal.isEmpty()) {
            return List.of();
        }
        JournalEvent first = JournalCodec.decode(journal.getFirst());
        if (first instanceof JournalEvent.GraphStarted) {
            return GraphRun.pendingIn(store, GraphHistory.of(store, id, journal));
        }
        if (!isAgents(first)) {
            return List.of();
        }
        RunHistory history = of(store, id, journal);
        return history.isPaused() ? history.pending(store) : List.of();
    }
}
