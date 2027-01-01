// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.observe.Segment;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.InvalidOutputException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSearch;
import uk.appsthatmatter.langbraid.core.tool.ToolSelection;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * One segment of an agent's run: call the model, run the tools it asks for, and repeat until it
 * answers or a tool call needs a person's decision. A run can resume in a new segment after a
 * pause or a crash.
 */
public final class AgentRun<T> {

    private final AgentDefinition<T> agent;
    private final RunScope run;
    private final ModelCaller modelCaller;
    private final OutputFormat<T> output;
    private final Conversation conversation = new Conversation();
    /** A message that is saved with the entry that follows it, or null. */
    private JournalEvent.MessageAdded unsaved;
    /** The results in that message that show only part of what was saved. */
    private List<SavedResults.Partial> unsavedPartials = List.of();
    private final ContextAssembler context;
    /** What a call that didn't fit would have sent, which is saved with the end of the run. */
    private JournalEvent.ContextAssembled tooLarge;
    private final RunCompactor runCompactor;
    /** What the run is, for the segments it starts. */
    private JournalEvent.RunOrigin origin;
    private String fingerprint;
    private List<TraceRef> traces = List.of();
    /** Whether the agent changed, so that the next call can't go on with what was sent before. */
    private boolean agentChanged;
    /** A new segment that is saved with the next model call, or null. */
    private NewSegment newSegment;
    /** Tools that the next model call is the first to have, and that are saved with it, or null. */
    private JournalEvent.ToolsAdded newTools;
    /** Whether the selector was already asked for the next model call. */
    private boolean toolsChosen;
    /** How many messages there were when a summary couldn't be used, or -1. */
    private int unusableSummaryAt = -1;

    /** Writes the start of a segment and says where to continue. */
    @FunctionalInterface
    private interface Opening {
        Turn open(Toolbox tools) throws InterruptedException;
    }

    /** @param causes what led to the next model call, and the calls that wrote the summary */
    private record NewSegment(JournalEvent.SegmentReason reason, List<String> causes) {}

    private AgentRun(AgentDefinition<T> agent, RunScope run) {
        this.agent = agent;
        this.run = run;
        this.modelCaller = new ModelCaller(agent, run);
        this.output = agent.output();
        ContextBudget budget = ContextBudget.of(agent);
        this.context = new ContextAssembler(agent, run, budget);
        this.runCompactor = new RunCompactor(agent, run, modelCaller);
        run.keepResults(new SavedResults(agent, run.runId(), budget));
        run.keepSkills(new LoadedSkills(agent.skills()));
    }

    /**
     * Runs the agent on the current thread.
     *
     * @param conversation the conversation that the run is the next turn of, or null
     */
    public static <T> RunResult<T> start(
            AgentDefinition<T> agent,
            String input,
            RunId id,
            Identity identity,
            ConversationId conversation,
            Consumer<RunEvent> onEvent,
            Cancellation cancellation) {
        RunId runId = id == null ? RunId.random() : id;
        // A refused turn isn't a run, so it is neither recorded nor observed.
        NewTurn newTurn = conversation == null
                ? null
                : NewTurn.check(agent.store(), conversation, runId, identity);
        try (RunControl control = RunControl.root(agent.limits(), agent.prices(), cancellation)) {
            RunScope run = RunScope.root(runId, agent.name(), identity,
                    control, agent.store(),
                    new EventSink(onEvent), agent.observer());
            AgentRun<T> agentRun = new AgentRun<>(agent, run);
            return agentRun.execute(
                    null, List.of(), tools -> agentRun.begin(tools, input, newTurn));
        }
    }

    /** Runs the agent as part of another run's tool call. */
    static <T> RunResult<T> startNested(
            AgentDefinition<T> agent, String input, CallScope caller) {
        try (RunControl control = caller.run().control().child(agent.limits(), agent.prices())) {
            RunScope run = RunScope.nested(agent.name(), control, caller);
            caller.run().journal().append(
                    new JournalEvent.AgentCalled(caller.callId(), run.runId().value()));
            AgentRun<T> agentRun = new AgentRun<>(agent, run);
            return agentRun.execute(null, List.of(), tools -> agentRun.begin(tools, input, null));
        }
    }

    /** Continues a run from its journal, on the current thread. */
    public static <T> RunResult<T> resume(
            AgentDefinition<T> agent,
            RunId id,
            List<Decision> decisions,
            boolean allowChangedAgent,
            Consumer<RunEvent> onEvent,
            Cancellation cancellation) {
        RunHistory history = RunHistory.read(agent.store(), id);
        if (history.started().parentRunId() != null) {
            throw new IllegalArgumentException(
                    "Run " + id + " was started by another agent. Resume that agent's run.");
        }
        if (history.finished() != null) {
            return ended(agent, id, history.finished());
        }
        if (history.started().conversationId() != null && cancellation.isCancelled()) {
            return giveUp(agent, history, onEvent, cancellation);
        }
        if (history.isPaused() && decisions.isEmpty()) {
            return new RunResult.AwaitingDecision<>(
                    id, history.pending(agent.store()), history.usage());
        }
        EarlierTurns earlier = earlierTurns(agent.store(), history);
        try (RunControl control = RunControl.resumed(agent.limits(), agent.prices(),
                cancellation, history.modelCalls(), history.usage(), history.cost())) {
            RunScope run = RunScope.resumed(history, agent.name(), control, agent.store(),
                    new EventSink(onEvent), agent.observer());
            AgentRun<T> agentRun = new AgentRun<>(agent, run);
            // Check everything before writing, so that a mistake doesn't end the run.
            Toolbox tools = new Toolbox(agent, run);
            String fingerprint = fingerprint(agent, tools);
            boolean changed = !fingerprint.equals(history.fingerprint());
            if (changed && !allowChangedAgent) {
                throw new ChangedAgentException(id);
            }
            agentRun.restoreTools(tools, history, earlier, changed);
            Checked checked = checkDecisions(history, decisions, tools, agent.store());
            checkContent(agent, agent.store(), history);
            run.results().addCarried(history.carriedResults(), true);
            run.results().addOwn(history.savedResults(), true);
            // Reasoning of this run goes on following the messages it was written after, even if
            // the agent has another model now.
            ModelInfo model = changed || history.model() == null
                    ? agent.model().info()
                    : history.model();
            agentRun.continueFrom(earlier, EarlierTurns.Origin.of(
                    fingerprint, model, history.firstTools()), tools);
            return agentRun.execute(tools, history.traces(), toolbox -> agentRun.reopen(
                    toolbox, history, fingerprint, changed, decisions, checked,
                    allowChangedAgent));
        }
    }

    /**
     * Ends a conversation's turn as cancelled, so that the conversation can go on without it. It
     * needs neither the agent's tools nor any decision, as either could be out of reach.
     */
    private static <T> RunResult<T> giveUp(AgentDefinition<T> agent, RunHistory history,
            Consumer<RunEvent> onEvent, Cancellation cancellation) {
        NestedRuns.cancel(agent.store(), history.id());
        try (RunControl control = RunControl.resumed(agent.limits(), agent.prices(),
                cancellation, history.modelCalls(), history.usage(), history.cost())) {
            RunScope run = RunScope.resumed(history, agent.name(), control, agent.store(),
                    new EventSink(onEvent), agent.observer());
            run.observe(Observed.segment(run.observer(),
                    new Segment(run.runId(), agent.name(), null, history.traces())));
            run.journal().append(run.opening(
                    new JournalEvent.RunResumed(history.fingerprint(), null)));
            run.events().runStarted(agent.name(), true);
            new AgentRun<>(agent, run).finish(RunStatus.CANCELLED, null, null, null);
            return new RunResult.Cancelled<>(run.runId(), control.usage());
        }
    }

    /**
     * Continues a run that a call of another run started, such as a graph step. Shows what it is
     * waiting for if there are no decisions, or returns its result if it has finished.
     *
     * @throws IllegalArgumentException if a decision doesn't match a pending call
     * @throws ChangedAgentException if the agent has changed and that isn't allowed
     */
    static <T> RunResult<T> resumeNested(
            AgentDefinition<T> agent,
            RunId id,
            List<Decision> decisions,
            boolean allowChangedAgent,
            CallScope caller) {
        RunStore store = caller.run().journal().store();
        RunHistory history = RunHistory.read(store, id);
        if (history.finished() != null) {
            return ended(agent, id, history.finished());
        }
        if (history.isPaused() && decisions.isEmpty()) {
            return new RunResult.AwaitingDecision<>(id, history.pending(store), history.usage());
        }
        try (RunControl control = caller.run().control().childResumed(agent.limits(),
                agent.prices(), history.modelCalls(), history.usage(), history.cost())) {
            RunScope run = RunScope.nestedResumed(history, agent.name(), control, caller);
            AgentRun<T> agentRun = new AgentRun<>(agent, run);
            Toolbox tools = new Toolbox(agent, run);
            String fingerprint = fingerprint(agent, tools);
            boolean changed = !fingerprint.equals(history.fingerprint());
            if (changed && !allowChangedAgent) {
                throw new ChangedAgentException(id);
            }
            agentRun.restoreTools(tools, history, EarlierTurns.NONE, changed);
            agentRun.conversation.startWithTools(history.firstTools());
            Checked checked = checkDecisions(history, decisions, tools, store);
            // The run that was resumed has checked them, unless it couldn't find this agent.
            run.results().addCarried(history.carriedResults(), false);
            run.results().addOwn(history.savedResults(), false);
            return agentRun.execute(tools, history.traces(), toolbox -> agentRun.reopen(
                    toolbox, history, fingerprint, changed, decisions, checked,
                    allowChangedAgent));
        }
    }

    /**
     * Checks decisions for a nested run without changing it, so that a mistake is found before
     * the calling run writes anything.
     *
     * @throws IllegalArgumentException if a decision doesn't match a pending call
     */
    static void checkNestedDecisions(
            AgentDefinition<?> agent, RunStore store, RunId id, List<Decision> decisions) {
        RunHistory history = RunHistory.read(store, id);
        RunContext context = new RunContext() {
            @Override
            public RunId runId() {
                return id;
            }

            @Override
            public String agentName() {
                return agent.name();
            }

            @Override
            public Cancellation cancellation() {
                return new Cancellation();
            }

            @Override
            public String user() {
                return history.started().user();
            }

            @Override
            public String tenant() {
                return history.started().tenant();
            }
        };
        Toolbox tools = new Toolbox(agent, context);
        restoreTools(tools, new LoadedSkills(agent.skills()), history, EarlierTurns.NONE,
                !fingerprint(agent, tools).equals(history.fingerprint()));
        checkDecisions(history, decisions, tools, store);
    }

    /** Checks what a nested run saved, if it hasn't finished. */
    static void checkNestedContent(AgentDefinition<?> agent, RunStore store, RunId id) {
        if (store.exists(id)) {
            RunHistory history = RunHistory.read(store, id);
            if (history.finished() == null) {
                checkContent(agent, store, history);
            }
        }
    }

    /**
     * Checks what a run and the unfinished runs below it saved, before any of them is changed,
     * so that the run can still be resumed once the content is back.
     */
    private static void checkContent(
            AgentDefinition<?> agent, RunStore store, RunHistory history) {
        SavedResults.check(agent, history);
        for (ToolCallState state : history.turn().values()) {
            if (state.output() != null || state.childRunId() == null) {
                continue;
            }
            for (Tool tool : agent.allTools()) {
                if (tool instanceof NestedRunTool nested
                        && tool.spec().name().equals(state.call().name())) {
                    nested.checkContent(store, new RunId(state.childRunId()));
                }
            }
        }
    }

    /**
     * The calls a nested run is waiting for, including those of the runs it called, or none if
     * it isn't paused.
     */
    static List<PendingDecision> pendingIn(RunStore store, RunId id) {
        return RunHistory.pendingIn(store, id);
    }

    /** Returns the result of a run that has already finished, as it was recorded. */
    private static <T> RunResult<T> ended(
            AgentDefinition<T> agent, RunId id, JournalEvent.RunFinished finished) {
        Usage usage = finished.usage();
        return switch (finished.status()) {
            case COMPLETED -> new RunResult.Completed<>(
                    id, agent.output().readStored(finished.outputJson()), usage);
            case LIMIT_REACHED -> new RunResult.LimitReached<>(id, finished.limit().name(), usage);
            case CANCELLED -> new RunResult.Cancelled<>(id, usage);
            case FAILED, AWAITING_DECISION -> throw new AgentException(
                    id, "The run failed: " + finished.error(), null);
        };
    }

    /**
     * The turns that a run continues from, or none if it isn't in a conversation, or has started
     * a new segment, which has their messages.
     */
    private static EarlierTurns earlierTurns(RunStore store, RunHistory history) {
        JournalEvent.RunOrigin started = history.started();
        return started.previousRunId() == null || history.segment() != null
                ? EarlierTurns.NONE
                : EarlierTurns.load(store, new ConversationId(started.conversationId()),
                        new RunId(started.previousRunId()));
    }

    /** Puts the messages of earlier turns before this run's own, with the tools they added. */
    private void continueFrom(EarlierTurns earlier, EarlierTurns.Origin origin, Toolbox tools) {
        EarlierTurns.Sent sent = earlier.sent(origin, !tools.specs().isEmpty(),
                name -> tools.find(name) != null, agent.prompts());
        conversation.startAfter(sent.messages(), earlier.summary());
        conversation.startWithTools(origin.firstTools());
        sent.laterTools().forEach(conversation::addTools);
        run.results().addEarlier(earlier.savedResults());
        context.answered(earlier.reported(EarlierTurns.Origin.of(
                origin.fingerprint(), agent.model().info(), origin.firstTools())));
    }

    private void restoreTools(
            Toolbox tools, RunHistory history, EarlierTurns earlier, boolean changed) {
        restoreTools(tools, run.skills(), history, earlier, changed);
    }

    /**
     * Makes the tools callable that the run and its earlier turns added, so that calls to them
     * can go on. Tools that were chosen, or whose skill was loaded, just before the run stopped
     * are not among them: as without a stop, {@link #offerTools} adds them before the next model
     * call.
     */
    private static void restoreTools(Toolbox tools, LoadedSkills skills, RunHistory history,
            EarlierTurns earlier, boolean changed) {
        skills.restore(history.skills());
        List<String> names = new ArrayList<>(earlier.addedTools());
        names.addAll(earlier.usedTools());
        history.firstTools().forEach(tool -> names.add(tool.name()));
        history.laterTools().forEach(
                later -> later.tools().forEach(tool -> names.add(tool.name())));
        if (changed || history.changed()) {
            // The agent can have got a selector since, and must still finish what it began.
            names.addAll(history.usedTools());
        }
        tools.restore(names, skills.names());
    }

    private static String fingerprint(AgentDefinition<?> agent, Toolbox tools) {
        String outputSchema = agent.output().requestSchemaJson();
        return tools.hasSelector()
                ? Fingerprint.of(agent.instructions(), tools.specs(), outputSchema,
                        agent.skillList(), tools.selectable())
                : Fingerprint.of(agent.instructions(), tools.specs(), outputSchema,
                        agent.skillList());
    }

    /**
     * Checks that each decision answers a call that waits, in this run or in a run that one of
     * its calls started, such as an agent used as a tool.
     */
    private static Checked checkDecisions(
            RunHistory history, List<Decision> decisions, Toolbox tools, RunStore store) {
        Map<String, ToolCallState> own = new HashMap<>();
        // The calls that wait in nested runs, with the call of this run that started each run.
        Map<String, ToolCallState> nested = new HashMap<>();
        for (ToolCallState state : history.turn().values()) {
            if (state.isAwaiting()) {
                own.put(state.callId(), state);
            } else if (!decisions.isEmpty() && state.output() == null
                    && state.childRunId() != null) {
                RunHistory.pendingIn(store, new RunId(state.childRunId()))
                        .forEach(pending -> nested.put(pending.callId(), state));
            }
        }
        Set<String> decided = new HashSet<>();
        Map<String, List<Decision>> forChildren = new LinkedHashMap<>();
        Map<String, ToolCallState> starters = new HashMap<>();
        for (Decision decision : decisions) {
            String callId = decision.callId();
            ToolCallState state = own.containsKey(callId) ? own.get(callId) : nested.get(callId);
            if (state == null || !decided.add(callId)) {
                throw new IllegalArgumentException("Call " + callId + " of run "
                        + history.id() + " is not waiting for a decision, or has two");
            }
            if (!own.containsKey(callId)) {
                forChildren.computeIfAbsent(state.childRunId(), id -> new ArrayList<>())
                        .add(decision);
                starters.put(state.childRunId(), state);
                continue;
            }
            if (decision.outcome() == Decision.Outcome.ARGUMENTS_REPLACED) {
                try {
                    tools.checkArguments(state.call().name(), decision.argumentsJson());
                } catch (InvalidJsonException e) {
                    throw new IllegalArgumentException(
                            "The replacement arguments are not valid: " + e.getMessage(), e);
                }
            }
        }
        forChildren.forEach((child, childDecisions) -> {
            String tool = starters.get(child).call().name();
            if (!(tools.find(tool) instanceof NestedRunTool nestedTool)) {
                throw new IllegalArgumentException("Tool " + tool + " of run " + history.id()
                        + " can no longer resume run " + child);
            }
            nestedTool.checkDecisions(store, new RunId(child), childDecisions);
        });
        return new Checked(own, forChildren);
    }

    /**
     * Decisions that were checked against a run's journal.
     *
     * @param own the calls of the run itself that wait, by call ID
     * @param forChildren the decisions for runs that the run's calls started, by run ID
     */
    private record Checked(
            Map<String, ToolCallState> own, Map<String, List<Decision>> forChildren) {}

    /**
     * Runs the segment and records how it ended.
     *
     * @param prepared the tools, if they were needed before the segment started
     * @param opening writes the start of the segment and says where to continue
     */
    private RunResult<T> execute(
            Toolbox prepared, List<TraceRef> earlierTraces, Opening opening) {
        CallScope caller = run.caller();
        run.observe(Observed.segment(run.observer(), new Segment(run.runId(), agent.name(),
                caller == null
                        ? null
                        : Observed.unwrap(caller.run().toolObservation(caller.callId())),
                earlierTraces)));
        try {
            Toolbox tools = prepared != null ? prepared : new Toolbox(agent, run);
            run.chosenTools().from(tools);
            Turn turn = opening.open(tools);
            return converse(tools, turn);
        } catch (InterruptedException e) {
            if (!run.control().isStopped()) {
                // Something other than LangBraid interrupted this thread, so leave it marked.
                Thread.currentThread().interrupt();
                run.control().cancel();
            }
            return stopped();
        } catch (ConflictException e) {
            // Another process owns the run now. It must not be changed or reported from here.
            run.control().cancel();
            run.observation().segmentEnded(RunStatus.FAILED, run.control().usage(), e);
            throw e;
        } catch (ModelException | RuntimeException e) {
            if (run.control().isStopped()) {
                return stopped();
            }
            throw failed(e);
        } catch (Error e) {
            recordFailure(e);
            run.control().cancel();
            throw e;
        }
    }

    /**
     * Starts a new run.
     *
     * @param newTurn the run's place in a conversation, or null
     */
    private Turn begin(Toolbox tools, String input, NewTurn newTurn)
            throws InterruptedException {
        CallScope caller = run.caller();
        String outputSchema = output.requestSchemaJson();
        Message message = Message.user(input);
        String fingerprint = fingerprint(agent, tools);
        if (newTurn != null) {
            EarlierTurns earlier = newTurn.earlier();
            run.skills().restore(earlier.skills());
            tools.restore(earlier.addedTools(), run.skills().names());
            tools.restore(earlier.usedTools(), run.skills().names());
            tools.offerToolsOf(run.skills().names());
            continueFrom(earlier, earlier.next(
                    fingerprint, agent.model().info(), tools.added()), tools);
        }
        // Nothing is written if this fails, as if a tool provider does.
        List<Message> messages = new ArrayList<>(conversation.messages());
        messages.add(message);
        JournalEvent.ToolsSelected chosen;
        InterruptedException interrupted = null;
        try {
            chosen = chooseTools(tools, messages);
        } catch (RunStopped e) {
            // The run is still recorded, and stops before its first model call.
            chosen = null;
        } catch (InterruptedException e) {
            chosen = null;
            interrupted = e;
        }
        if (chosen != null && conversation.earlierSize() == 0) {
            // Nothing was sent yet, so they can be there from the start.
            tools.offerChosen(run.chosenTools().names());
            conversation.startWithTools(tools.added());
        }
        if (newTurn != null) {
            newTurn.log(agent.name());
        }
        RunId previous = newTurn == null ? null : newTurn.previous();
        JournalEvent.RunStarted started = new JournalEvent.RunStarted(
                agent.name(),
                fingerprint,
                caller == null ? null : caller.runId().value(),
                caller == null ? null : caller.callId(),
                agent.instructions(),
                tools.specs(),
                outputSchema,
                agent.maxOutputTokens(),
                message,
                run.user(),
                run.tenant(),
                newTurn == null ? null : newTurn.conversation().value(),
                previous == null ? null : previous.value(),
                added(newTurn == null ? List.of() : newTurn.earlier().addedTools()));
        List<JournalEvent> opening = run.opening(started);
        if (chosen != null) {
            opening.add(chosen);
        }
        run.journal().append(opening);
        identify(JournalEvent.RunOrigin.of(started), fingerprint, List.of());
        if (newTurn != null) {
            newTurn.started();
        }
        run.events().runStarted(agent.name(), false);
        conversation.add(message);
        if (interrupted != null) {
            throw interrupted;
        }
        return Turn.callModel(List.of());
    }

    /**
     * What the conversation starts with beyond the agent's definition, or null if nothing.
     *
     * @param earlierTools the names of all tools that earlier turns added
     */
    private JournalEvent.Added added(List<String> earlierTools) {
        List<JournalEvent.LoadedSkill> skills = run.skills().all();
        List<ToolSpec> first = conversation.firstTools();
        List<String> others = new ArrayList<>(earlierTools);
        first.forEach(tool -> others.remove(tool.name()));
        return skills.isEmpty() && first.isEmpty() && others.isEmpty()
                ? null
                : new JournalEvent.Added(skills, first, others.isEmpty() ? null : others);
    }

    /** Remembers what a new segment says about the run. */
    private void identify(
            JournalEvent.RunOrigin value, String current, List<TraceRef> earlierTraces) {
        origin = value;
        fingerprint = current;
        traces = new ArrayList<>(earlierTraces);
        if (run.observation().trace() != null) {
            traces.add(run.observation().trace());
        }
    }

    /** Starts a new segment of a run from its journal. */
    private Turn reopen(
            Toolbox tools,
            RunHistory history,
            String fingerprint,
            boolean changed,
            List<Decision> decisions,
            Checked checked,
            boolean allowChangedAgent) {
        JournalEvent.Definition changedTo = changed
                ? new JournalEvent.Definition(agent.instructions(), tools.specs(),
                        output.requestSchemaJson(), agent.maxOutputTokens())
                : null;
        List<JournalEvent> opening =
                run.opening(new JournalEvent.RunResumed(fingerprint, changedTo));
        for (Decision decision : decisions) {
            ToolCallState state = checked.own().get(decision.callId());
            if (state == null) {
                // The run that waits for it records it when it resumes.
                continue;
            }
            JournalEvent.DecisionMade made = new JournalEvent.DecisionMade(decision.callId(),
                    decision.outcome(), decision.decidedBy(), decision.reason(),
                    decision.argumentsJson());
            opening.add(made);
            state.decided(made);
        }
        run.journal().append(opening);
        identify(history.started(), fingerprint, history.traces());
        run.events().runStarted(agent.name(), true);
        Map<String, String> childRuns = new HashMap<>();
        for (ToolCallState state : history.turn().values()) {
            if (state.output() == null && state.childRunId() != null) {
                childRuns.put(state.callId(), state.childRunId());
            }
        }
        run.resumeChildren(childRuns, checked.forChildren(), allowChangedAgent);
        JournalEvent.SegmentStarted segment = history.segment();
        if (segment == null) {
            history.messages().forEach(conversation::add);
        } else {
            List<Message> earlier = segment.messages().subList(0, segment.earlier());
            conversation.startSegment(new SegmentContent(earlier, history.messages(),
                    segment.input(), segment.summary()), segment.firstMessage());
            context.startSegment(segment.rate());
        }
        agentChanged = changed || history.changed();
        if (agentChanged) {
            // The segment that the next call starts has them as the agent defines them now.
            conversation.startWithTools(tools.added());
        } else {
            if (segment != null) {
                conversation.startWithTools(history.firstTools());
            }
            history.laterTools().forEach(later -> conversation.addTools(new ToolAddition(
                    conversation.earlierSize() + later.afterMessage(), later.tools())));
        }
        run.chosenTools().add(history.chosenTools());
        toolsChosen = !changed && history.toolsChosen();
        if (!changed) {
            runCompactor.resume(history);
            ModelInfo next = agent.model().info();
            if (history.reported(next) != null) {
                context.answered(history.reported(next));
            }
            context.decided(history.unanswered(next));
        }
        ChatResponse response = history.response();
        if (response == null) {
            return Turn.callModel(history.causes());
        }
        checkStopReason(response);
        return new Turn(history.responseCallId(), response.message(),
                conversation.position(conversation.size() - 1), null, history.turn());
    }

    private RunResult<T> converse(Toolbox tools, Turn first)
            throws ModelException, InterruptedException {
        Turn turn = first;
        int repairs = 0;
        while (true) {
            if (turn.message() == null) {
                turn = callModel(tools, turn.causes());
            }
            Optional<String> answer = answerIn(turn.message());
            if (answer.isEmpty()) {
                turn.complete();
                ToolRound round = runTools(turn, tools);
                if (round.waits()) {
                    return pause(turn, round);
                }
                turn = Turn.callModel(round.causes());
                continue;
            }
            try {
                T result = output.read(answer.get());
                turn.complete();
                finish(RunStatus.COMPLETED, Json.write(result), null, null);
                return new RunResult.Completed<>(run.runId(), result, run.control().usage());
            } catch (InvalidJsonException e) {
                turn.discard();
                if (repairs++ >= agent.maxOutputRepairs()) {
                    throw new InvalidOutputException(run.runId(),
                            "The answer is not valid: " + e.getMessage(), answer.get());
                }
                addMessage(repairRequest(turn.message(), e.getMessage()));
                turn = Turn.callModel(List.of(turn.callId()));
            }
        }
    }

    private Turn callModel(Toolbox tools, List<String> causes)
            throws ModelException, InterruptedException {
        run.control().checkStopped();
        run.control().checkTokens();
        ContextAssembler.Assembly assembly = prepare(tools, causes);
        ChatRequest request = assembly.request();
        CallScope call = run.newCall();
        ModelOutput stream = new ModelOutput(run.events(), call.callId(), agent.holdText());
        ModelInfo model = agent.model().info();
        JournalEvent started = new JournalEvent.ModelCallStarted(
                call.callId(), newSegment == null ? causes : newSegment.causes(),
                model.provider(), model.model(), conversation.size(),
                conversation.earlierSize() == 0 ? null : conversation.earlierSize(),
                conversation.summary() == null ? null : conversation.summary().tools(), null);
        List<JournalEvent> events = new ArrayList<>();
        if (newSegment != null) {
            events.add(segmentStarted());
            // The segment has the message.
            unsaved = null;
        }
        if (newTools != null) {
            events.add(newTools);
        }
        events.add(started);
        if (assembly.event() != null) {
            events.add(assembly.eventFor(call.callId()));
        }
        append(events);
        newSegment = null;
        newTools = null;
        ModelCaller.Answer answer = modelCaller.call(request, call, stream);
        ChatResponse response = answer.response();
        run.journal().append(
                new JournalEvent.ModelCallFinished(call.callId(), response, answer.cost()));
        toolsChosen = false;
        if (response.stopReason() != StopReason.COMPLETE
                && response.stopReason() != StopReason.TOOL_CALLS) {
            // The run fails below, so nothing streamed for this call is final.
            stream.discard();
        }
        checkStopReason(response);
        context.answered(ContextAssembler.reported(conversation.size(),
                response.usage().inputTokens(), answer.attempted(), answer.changedRequest()));
        int position = conversation.add(response.message());
        return new Turn(call.callId(), response.message(), position, stream, Map.of());
    }

    /**
     * Works out what the next call sends. Starts a new segment first if the agent changed, or if
     * the conversation is getting too long and the agent has a compactor.
     *
     * @param causes what led to the call
     * @throws RunStopped if the call doesn't fit its budget and can't be made to
     */
    private ContextAssembler.Assembly prepare(Toolbox tools, List<String> causes)
            throws ModelException, InterruptedException {
        if (agentChanged) {
            startSegment(JournalEvent.SegmentReason.AGENT_CHANGED,
                    SegmentContent.all(conversation), causes, 1);
            agentChanged = false;
        }
        JournalEvent.ToolsSelected chosen = chooseTools(tools, conversation.messages());
        if (chosen != null) {
            // At once, so that the choice isn't made again. A message that waits to be saved goes
            // on waiting, because it can still be shortened.
            run.journal().append(chosen);
        }
        offerTools(tools, causes);
        boolean unsent = unsaved != null || newSegment != null;
        // A call that was already decided is sent as it was.
        boolean canCompact = agent.compactor() != null && !context.isDecided(unsent);
        Message last = conversation.messages().getLast();
        if (canCompact) {
            // Older messages are summarised before the latest results are shortened for them.
            ContextAssembler.Assembly whole = assemble(tools, false);
            if (runCompactor.isUnfinished() || whole.isCrowded() && unusableSummaryAt < 0) {
                ContextAssembler.Assembly shorter = makeRoom(whole, tools, causes, false);
                if (shorter != null) {
                    return shorter;
                }
            }
            if (whole.fits()) {
                return whole;
            }
        }
        ContextAssembler.Assembly assembly = assemble(tools, unsent);
        if (assembly.fits()) {
            return assembly;
        }
        ContextAssembler.Assembly shorter = null;
        if (canCompact && unusableSummaryAt != conversation.size()) {
            conversation.replaceUnsent(last);
            shorter = makeRoom(assembly, tools, causes, true);
        }
        if (shorter == null) {
            throw tooLarge(assembly);
        }
        return shorter;
    }

    /**
     * Asks the agent's selector for more tools, unless it was already asked for the next model
     * call. Whoever calls it must save the choice before anything is sent.
     *
     * @return the choice, which can be to add nothing, or null if there was none to make
     * @throws AgentException if the selector fails or chooses a tool that doesn't exist
     */
    private JournalEvent.ToolsSelected chooseTools(Toolbox tools, List<Message> messages)
            throws InterruptedException {
        ToolSelector selector = agent.toolSelector();
        List<ToolSpec> available = tools.available();
        // With a search the model chooses.
        if (selector == null || selector instanceof ToolSearch || toolsChosen
                || available.isEmpty()) {
            return null;
        }
        run.control().checkStopped();
        Collection<String> answer;
        try {
            answer = Interruptible.run(run.cancellation(), () -> selector.select(
                    new ToolSelection(run, messages, tools.offered(), available)));
        } catch (InterruptedException e) {
            run.control().checkStopped();
            throw e;
        } catch (Exception e) {
            run.control().checkStopped();
            throw new AgentException(
                    run.runId(), "The tool selector failed: " + e.getMessage(), e);
        }
        run.control().checkStopped();
        Set<String> names = checkChoice(answer, tools);
        List<String> chosen = available.stream().map(ToolSpec::name)
                .filter(names::contains).toList();
        run.chosenTools().add(chosen);
        toolsChosen = true;
        return new JournalEvent.ToolsSelected(null, chosen);
    }

    private Set<String> checkChoice(Collection<String> answer, Toolbox tools) {
        if (answer == null) {
            throw new AgentException(run.runId(), "The tool selector returned null", null);
        }
        Set<String> known = new HashSet<>();
        tools.offered().forEach(tool -> known.add(tool.name()));
        tools.selectable().forEach(tool -> known.add(tool.name()));
        for (String name : answer) {
            if (!known.contains(name)) {
                throw new AgentException(run.runId(), "The tool selector chose " + name
                        + ", which is not one of the tools it can choose", null);
            }
        }
        return new HashSet<>(answer);
    }

    /**
     * Gives the model the tools that became available since its last call: those of skills that
     * it loaded, those that were chosen, and whatever else was given to {@link Toolbox#offer}.
     * This is the only place that adds tools during a run. It adds each tool once,
     * however often it is offered.
     *
     * <p>If every model that may get the request accepts added tools, they go after the latest
     * message, and {@link #callModel} saves them as {@link JournalEvent.ToolsAdded} together
     * with the start of the call. Otherwise a new segment has all added tools from its start,
     * and says so itself. All tools that are added before one call need only one of either.
     *
     * <p>Nothing is written here, so a run that stops before the call decides again from what
     * the journal says was loaded or chosen.
     */
    private void offerTools(Toolbox tools, List<String> causes) {
        tools.offerToolsOf(run.skills().names());
        tools.offerChosen(run.chosenTools().names());
        Set<String> sent = conversation.addedToolNames();
        List<ToolSpec> missing = tools.added().stream()
                .filter(tool -> !sent.contains(tool.name())).toList();
        boolean canAdd = agent.model().info().supports(ModelInfo.Capability.TOOL_ADDITIONS);
        // The run can go on with a model that doesn't accept what another one was sent.
        boolean mustRestart = !canAdd && !conversation.laterTools().isEmpty();
        if (missing.isEmpty() && !mustRestart) {
            return;
        }
        if (canAdd && newSegment == null) {
            conversation.addTools(missing);
            newTools = new JournalEvent.ToolsAdded(conversation.size(), missing);
            return;
        }
        if (newSegment == null) {
            startSegment(JournalEvent.SegmentReason.TOOLS_ADDED,
                    SegmentContent.all(conversation), causes,
                    context.measuredRate(request(tools), conversation.earlierSize()));
        }
        List<ToolSpec> all = new ArrayList<>(conversation.firstTools());
        all.addAll(missing);
        conversation.startWithTools(all);
    }

    /** What the next call would send if nothing had to be shortened. */
    private ChatRequest request(Toolbox tools) {
        List<ToolSpec> first = new ArrayList<>(tools.specs());
        first.addAll(conversation.firstTools());
        return new ChatRequest(agent.instructions(), conversation.messages(), first,
                output.requestSchemaJson(), agent.maxOutputTokens(), conversation.laterTools());
    }

    /**
     * @param shorten whether the latest tool results can be shortened if they don't fit, which
     *     they can until they are sent
     */
    private ContextAssembler.Assembly assemble(Toolbox tools, boolean shorten) {
        ContextAssembler.Assembly assembly =
                context.assemble(request(tools), conversation, shorten, unsavedPartials);
        if (shorten) {
            Message sent = assembly.request().messages().getLast();
            conversation.replaceUnsent(sent);
            if (newSegment == null) {
                unsaved = new JournalEvent.MessageAdded(sent);
            }
        }
        return assembly;
    }

    /**
     * Replaces the older part of the conversation by a summary. This is the only place that does
     * something about a conversation that is too long. Every tool call has its result here, and
     * nothing has been written for the next call yet.
     *
     * @param mustFit whether the call can't be made otherwise. If not, only a summary that saves
     *     enough is worth a call.
     * @return what to send instead, which fits, or null if there is nothing to summarise or no
     *     usable summary
     * @throws RunStopped if the call doesn't fit even so. It isn't tried twice, so a run can't
     *     go on summarising without end.
     */
    private ContextAssembler.Assembly makeRoom(ContextAssembler.Assembly full, Toolbox tools,
            List<String> causes, boolean mustFit) throws ModelException, InterruptedException {
        RunCompactor.Plan plan = runCompactor.plan(conversation, full, mustFit);
        if (plan == null) {
            return null;
        }
        List<String> before = newSegment == null ? causes : newSegment.causes();
        RunCompactor.Result result = runCompactor.compact(conversation, plan, before);
        // One that saves nothing isn't worth replacing a conversation that can still fit.
        if (result == null || !mustFit && ContextAssembler.size(result.content().messages())
                >= ContextAssembler.size(conversation.messages())) {
            unusableSummaryAt = conversation.size();
            return null;
        }
        unusableSummaryAt = -1;
        List<String> all = new ArrayList<>(before);
        all.addAll(result.calls());
        startSegment(JournalEvent.SegmentReason.CONTEXT, result.content(), all,
                plan.rate());
        ContextAssembler.Assembly shorter = assemble(tools, true);
        if (!shorter.fits()) {
            throw tooLarge(shorter);
        }
        return shorter;
    }

    /**
     * Starts a new segment: the model is sent these messages from the next call on, instead of
     * the conversation so far. This is the only way to leave anything out, or to change the
     * instructions or tools that the model was given.
     *
     * <p>Call it just before a model call, when every tool call of the run has its result and the
     * next request isn't assembled yet. The tools are those of the {@link Toolbox} that the
     * request is then assembled with, and all tools that were added before are sent from the
     * start. Nothing is written here: {@link #callModel} saves the
     * segment together with the start of the call, so a run that stops in between decides again
     * from what it had before. Its last message counts as not sent, so it can still be shortened.
     *
     * <p>It can be called again before that call, for example to summarise what an agent that
     * changed can't send either. Then the last segment is the one that is saved.
     *
     * @param content from {@link SegmentContent#all} to keep every message
     * @param causes what led to the next call
     * @param rate tokens for each estimated token, or 1 if it isn't known for what is sent now
     */
    private void startSegment(JournalEvent.SegmentReason reason, SegmentContent content,
            List<String> causes, double rate) {
        int first = newSegment != null
                ? conversation.first()
                : conversation.position(conversation.size() - (unsaved == null ? 0 : 1));
        newSegment = new NewSegment(
                newSegment == null ? reason : newSegment.reason(), causes);
        conversation.startSegment(content, first);
        // The segment has them from its start.
        newTools = null;
        // What was reported or decided was about other messages.
        context.startSegment(rate);
        run.results().keepMentioned(conversation.messages());
    }

    /** Everything that is needed to go on from here. See {@link JournalEvent.SegmentStarted}. */
    private JournalEvent segmentStarted() {
        return new JournalEvent.SegmentStarted(newSegment.reason(), origin, fingerprint,
                conversation.summary(), conversation.messages(), conversation.earlierSize(),
                conversation.inputPosition() - conversation.earlierSize(), conversation.first(),
                newSegment.causes(), run.lastCallNumber(), run.control().modelCalls(),
                run.control().usage(), run.control().runCost(), run.results().carried(),
                List.copyOf(traces), context.segmentRate(), added(List.of()));
    }

    /** Ends the run because the next call can't be made to fit. */
    private RunStopped tooLarge(ContextAssembler.Assembly assembly) {
        tooLarge = assembly.eventFor(null);
        run.control().reachLimit(Limit.CONTEXT, tooLarge.budget(), tooLarge.tokens());
        return new RunStopped();
    }

    private void checkStopReason(ChatResponse response) {
        switch (response.stopReason()) {
            case COMPLETE, TOOL_CALLS -> { }
            // The response may be incomplete, so its tool calls must not run.
            case MAX_TOKENS -> throw new AgentException(run.runId(),
                    "The model reached its output limit of " + agent.maxOutputTokens()
                            + " tokens before it finished", null);
            case REFUSED -> throw new AgentException(
                    run.runId(), "The model refused to answer", null);
            default -> throw new AgentException(
                    run.runId(), "The model stopped for an unknown reason", null);
        }
    }

    /** Returns the model's answer, or nothing if it wants to use tools first. */
    private Optional<String> answerIn(Message message) {
        List<Part.ToolCall> calls = message.toolCalls();
        if (calls.isEmpty()) {
            return Optional.of(message.text());
        }
        if (calls.size() == 1 && submitsOutput(calls.getFirst())) {
            return Optional.of(calls.getFirst().argumentsJson());
        }
        return Optional.empty();
    }

    private boolean submitsOutput(Part.ToolCall call) {
        return output.needsTool() && call.name().equals(agent.prompts().outputToolName());
    }

    private Message repairRequest(Message answer, String problem) {
        List<Part.ToolCall> calls = answer.toolCalls();
        if (calls.isEmpty()) {
            return Message.user(output.needsTool()
                    ? agent.prompts().outputToolNotCalled()
                    : agent.prompts().invalidOutput(problem));
        }
        ToolOutput rejection = ToolOutput.error(agent.prompts().invalidOutput(problem));
        return new Message(Message.Role.TOOL, List.of(toolResult(calls.getFirst(), rejection)));
    }

    /**
     * Runs the tools that can run, and adds their results in one message once every call has a
     * result. Calls that need a decision are left waiting.
     */
    private ToolRound runTools(Turn turn, Toolbox tools) throws InterruptedException {
        Map<String, ToolOutput> results = new HashMap<>();
        List<ToolRequest> runnable = new ArrayList<>();
        List<ToolCallState> waiting = new ArrayList<>();
        List<ToolCallState> states = request(turn, tools);
        for (ToolCallState state : states) {
            Part.ToolCall call = state.call();
            switch (plan(state, tools)) {
                case Plan.Done done -> results.put(call.id(), done.output());
                case Plan.Reject reject -> results.put(call.id(), reject(turn, state, reject));
                case Plan.Run go -> runnable.add(new ToolRequest(run.call(state.callId()),
                        turn.callId(), go.call(), tools.find(call.name()), state.effect(),
                        state.startedArgumentsJson() != null));
                case Plan.Wait wait -> waiting.add(state);
            }
        }
        for (Part.ToolCall call : turn.message().toolCalls()) {
            if (submitsOutput(call)) {
                results.put(call.id(), ToolOutput.error(agent.prompts().outputToolNotAlone()));
            }
        }
        ToolRunner runner = new ToolRunner(agent, run, tools.names());
        Iterator<ToolOutput> outputs = runner.run(runnable).iterator();
        List<PendingDecision> nestedPending = new ArrayList<>();
        for (ToolRequest request : runnable) {
            ToolOutput output = outputs.next();
            String callId = request.scope().callId();
            if (output == null && runner.unknownOutcomes().containsKey(callId)) {
                // The tool timed out and may have taken effect, as if the run had crashed.
                ToolCallState state = states.stream()
                        .filter(each -> each.callId().equals(callId)).findFirst().orElseThrow();
                state.started(runner.unknownOutcomes().get(callId));
                waiting.add(state);
            } else if (output == null) {
                nestedPending.addAll(runner.waiting().get(callId));
            } else {
                results.put(request.call().id(), output);
            }
        }
        if (!waiting.isEmpty() || !nestedPending.isEmpty()) {
            return new ToolRound(List.of(), waiting, nestedPending);
        }
        List<Part> parts = new ArrayList<>();
        for (Part.ToolCall call : turn.message().toolCalls()) {
            parts.add(toolResult(call, results.get(call.id())));
        }
        addMessage(new Message(Message.Role.TOOL, parts));
        unsavedPartials = states.stream().map(run.results()::partial)
                .filter(Objects::nonNull).toList();
        List<String> callIds = states.stream().map(ToolCallState::callId).toList();
        return new ToolRound(callIds.isEmpty() ? List.of(turn.callId()) : callIds,
                List.of(), List.of());
    }

    /**
     * Returns the state of each of the response's tool calls, in order, without those that
     * submit the output. Calls that the journal doesn't have yet are saved together.
     */
    private List<ToolCallState> request(Turn turn, Toolbox tools) {
        List<ToolCallState> states = new ArrayList<>();
        List<JournalEvent> requested = new ArrayList<>();
        for (Part.ToolCall call : turn.message().toolCalls()) {
            if (submitsOutput(call)) {
                continue;
            }
            ToolCallState state = turn.states().get(call.id());
            if (state == null) {
                String callId = run.newCall().callId();
                ToolEffect effect = tools.effectOf(call.name());
                requested.add(new JournalEvent.ToolRequested(
                        callId, turn.callId(), call, effect));
                state = new ToolCallState(callId, call, effect);
            }
            states.add(state);
        }
        run.journal().append(requested);
        return states;
    }

    /** Decides what to do with a tool call, from what is known about it. */
    private Plan plan(ToolCallState state, Toolbox tools) {
        Part.ToolCall call = state.call();
        if (state.output() != null) {
            return new Plan.Done(state.output());
        }
        JournalEvent.DecisionMade decision = state.decision();
        if (decision != null) {
            return switch (decision.outcome()) {
                case REJECTED -> new Plan.Reject(decision.reason());
                case APPROVED -> new Plan.Run(withArguments(call, state.startedArgumentsJson()));
                case ARGUMENTS_REPLACED ->
                        new Plan.Run(withArguments(call, decision.argumentsJson()));
            };
        }
        if (state.startedArgumentsJson() != null
                && tools.find(call.name()) instanceof NestedRunTool) {
            // The call started a run of its own, whose journal says what it has done. If the
            // call's start was saved but the run's wasn't, nothing ran in between.
            return new Plan.Run(withArguments(call, state.startedArgumentsJson()));
        }
        if (state.startedArgumentsJson() != null) {
            // The tool was running when the run stopped, so its outcome is unknown.
            return state.effect() == ToolEffect.SIDE_EFFECT
                    ? new Plan.Wait(PendingDecision.Reason.OUTCOME_UNKNOWN)
                    : new Plan.Run(withArguments(call, state.startedArgumentsJson()));
        }
        if (agent.requiresApproval(call.name()) && hasValidArguments(call, tools)) {
            return new Plan.Wait(PendingDecision.Reason.APPROVAL_REQUIRED);
        }
        // Invalid arguments are reported to the model without asking anyone.
        return new Plan.Run(call);
    }

    private static Part.ToolCall withArguments(Part.ToolCall call, String argumentsJson) {
        return argumentsJson == null
                ? call
                : new Part.ToolCall(call.id(), call.name(), argumentsJson, call.providerData());
    }

    private static boolean hasValidArguments(Part.ToolCall call, Toolbox tools) {
        try {
            tools.checkArguments(call.name(), call.argumentsJson());
            return true;
        } catch (InvalidJsonException e) {
            return false;
        }
    }

    private ToolOutput reject(Turn turn, ToolCallState state, Plan.Reject reject) {
        String tool = state.call().name();
        String reason = reject.reason() == null ? "no reason given" : reject.reason();
        ToolOutput rejection = ToolOutput.error(
                state.requestedReason() == PendingDecision.Reason.OUTCOME_UNKNOWN
                        ? agent.prompts().toolNotRepeated(tool, reason)
                        : agent.prompts().toolRejected(tool, reason));
        run.journal().append(new JournalEvent.ToolFinished(state.callId(), rejection));
        run.events().toolFinished(
                state.callId(), turn.callId(), tool, RunEvent.ToolStatus.REJECTED);
        return rejection;
    }

    /**
     * Asks for the decisions that the round waits for, and pauses the run. The pause is saved
     * after the requests are reported: if the process dies in between, the run resumes and
     * reports them again. A paused run would not.
     */
    private RunResult<T> pause(Turn turn, ToolRound round) {
        List<JournalEvent> requested = new ArrayList<>();
        for (ToolCallState state : round.waiting()) {
            if (!state.isAwaiting()) {
                PendingDecision.Reason reason = state.startedArgumentsJson() == null
                        ? PendingDecision.Reason.APPROVAL_REQUIRED
                        : PendingDecision.Reason.OUTCOME_UNKNOWN;
                requested.add(new JournalEvent.DecisionRequested(state.callId(), reason));
                state.awaiting(reason);
            }
        }
        run.journal().append(requested);
        List<PendingDecision> pending = new ArrayList<>();
        for (ToolCallState state : round.waiting()) {
            PendingDecision decision = state.pending(agent.name());
            run.events().decisionRequested(turn.callId(), decision);
            pending.add(decision);
        }
        pending.addAll(round.nestedPending());
        Usage usage = run.control().usage();
        run.journal().append(new JournalEvent.RunPaused(usage, run.control().runCost()));
        run.events().runFinished(RunStatus.AWAITING_DECISION);
        run.observation().segmentEnded(RunStatus.AWAITING_DECISION, usage, null);
        return new RunResult.AwaitingDecision<>(run.runId(), pending, usage);
    }

    private static Part.ToolResult toolResult(Part.ToolCall call, ToolOutput output) {
        return new Part.ToolResult(call.id(), call.name(), output.content(), output.error());
    }

    /**
     * Adds a message that can be made again from the journal, so it is only saved with the entry
     * that follows it: the start of the next model call, or the end of the run.
     */
    private void addMessage(Message message) {
        unsaved = new JournalEvent.MessageAdded(message);
        unsavedPartials = List.of();
        conversation.add(message);
    }

    /** Saves the events, after the message that still has to be saved if there is one. */
    private void append(List<JournalEvent> events) {
        List<JournalEvent> all = new ArrayList<>();
        if (unsaved != null) {
            all.add(unsaved);
        }
        all.addAll(events);
        run.journal().append(all);
        unsaved = null;
        unsavedPartials = List.of();
    }

    private RunResult<T> stopped() {
        Stop stop = run.control().reason();
        Usage usage = run.control().usage();
        if (stop.isCancellation()) {
            finish(RunStatus.CANCELLED, null, null, null);
            return new RunResult.Cancelled<>(run.runId(), usage);
        }
        finish(RunStatus.LIMIT_REACHED, null, null,
                new JournalEvent.LimitUse(stop.limit(), stop.allowed(), stop.used()));
        return new RunResult.LimitReached<>(run.runId(), stop.limit(), usage);
    }

    private AgentException failed(Exception cause) {
        recordFailure(cause);
        return cause instanceof AgentException e && e.run().equals(run.runId())
                ? e
                : new AgentException(run.runId(), "The run failed: " + cause.getMessage(), cause);
    }

    /** Keeps the original failure even if it can't be recorded. */
    private void recordFailure(Throwable cause) {
        try {
            finish(RunStatus.FAILED, null, String.valueOf(cause.getMessage()), null);
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
        run.observation().segmentEnded(RunStatus.FAILED, run.control().usage(), cause);
    }

    private void finish(
            RunStatus status, String outputJson, String error, JournalEvent.LimitUse limit) {
        if (!run.journal().canFinish()) {
            return;
        }
        Usage usage = run.control().usage();
        JournalEvent finished = new JournalEvent.RunFinished(
                status, outputJson, error, limit, usage, run.control().runCost());
        append(tooLarge == null ? List.of(finished) : List.of(tooLarge, finished));
        run.events().runFinished(status);
        if (status != RunStatus.FAILED) {
            run.observation().segmentEnded(status, usage, null);
        }
    }

    /** What to do with one tool call. */
    private sealed interface Plan {

        /** The call has finished. */
        record Done(ToolOutput output) implements Plan {}

        /** A person rejected it. */
        record Reject(String reason) implements Plan {}

        record Run(Part.ToolCall call) implements Plan {}

        record Wait(PendingDecision.Reason reason) implements Plan {}
    }

    /**
     * The outcome of running a model response's tools.
     *
     * @param causes what led to the next model call, if no call is waiting
     * @param waiting the run's own calls that need a decision
     * @param nestedPending the calls that wait in runs that this round's calls started
     */
    private record ToolRound(List<String> causes, List<ToolCallState> waiting,
            List<PendingDecision> nestedPending) {

        boolean waits() {
            return !waiting.isEmpty() || !nestedPending.isEmpty();
        }
    }
}
