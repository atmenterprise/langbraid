// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.observe.Segment;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/**
 * One segment of a graph's run: visit nodes from the start, following edges and routes, until
 * the graph ends or every unfinished branch waits for a person.
 *
 * <p>A resumed run visits the same nodes again in the same order. Each visit has a path, such as
 * {@code 3:research/web/0:search}, that stays the same between segments. Visits that finished
 * are not repeated: their recorded state and route are used instead.
 */
public final class GraphRun<S extends Record> {

    private final GraphDefinition<S> graph;
    private final RunScope run;
    /** By path. Each is changed only by the flow that visits it. */
    private final Map<String, StepState> steps;
    /** Decisions for the agents' runs, by run. Removed when they are passed on. */
    private final Map<String, List<Decision>> childDecisions;
    private final boolean allowChangedAgent;
    private final AtomicInteger stepCount;
    private final BranchSlots branchSlots;

    private GraphRun(
            GraphDefinition<S> graph,
            RunScope run,
            Map<String, StepState> steps,
            Map<String, List<Decision>> childDecisions,
            boolean allowChangedAgent) {
        this.graph = graph;
        this.run = run;
        this.steps = new ConcurrentHashMap<>(steps);
        this.childDecisions = new ConcurrentHashMap<>(childDecisions);
        this.allowChangedAgent = allowChangedAgent;
        this.stepCount = new AtomicInteger(steps.size());
        this.branchSlots = new BranchSlots(graph.maxParallelBranches());
    }

    /** Runs the graph on the current thread. */
    public static <S extends Record> RunResult<S> start(
            GraphDefinition<S> graph, S input, RunId id, Identity identity,
            Consumer<RunEvent> onEvent, Cancellation cancellation) {
        Objects.requireNonNull(input, "input");
        try (RunControl control = RunControl.root(graph.limits(), Prices.none(), cancellation)) {
            RunScope run = RunScope.root(id == null ? RunId.random() : id, graph.name(), identity,
                    control, graph.store(),
                    new EventSink(onEvent), graph.observer());
            GraphRun<S> graphRun = new GraphRun<>(graph, run, Map.of(), Map.of(), false);
            return graphRun.execute(List.of(), () -> graphRun.begin(input));
        }
    }

    /** Runs the graph as part of another run's tool call. */
    static <S extends Record> RunResult<S> startNested(
            GraphDefinition<S> graph, S input, CallScope caller) {
        try (RunControl control = caller.run().control().child(graph.limits(), Prices.none())) {
            RunScope run = RunScope.nested(graph.name(), control, caller);
            caller.run().journal().append(
                    new JournalEvent.AgentCalled(caller.callId(), run.runId().value()));
            GraphRun<S> graphRun = new GraphRun<>(graph, run, Map.of(), Map.of(), false);
            return graphRun.execute(List.of(), () -> graphRun.begin(input));
        }
    }

    /**
     * Continues a run from its journal, on the current thread.
     *
     * @param decisions about the graph's own steps, or about tool calls of the agents it runs
     */
    public static <S extends Record> RunResult<S> resume(
            GraphDefinition<S> graph,
            RunId id,
            List<Decision> decisions,
            boolean allowChangedAgent,
            Consumer<RunEvent> onEvent,
            Cancellation cancellation) {
        GraphHistory history = GraphHistory.read(graph.store(), id);
        if (history.started().parentRunId() != null) {
            throw new IllegalArgumentException(
                    "Run " + id + " was started by another run. Resume that run instead.");
        }
        if (history.finished() != null) {
            return ended(graph, id, history.finished());
        }
        if (history.isPaused() && decisions.isEmpty()) {
            return new RunResult.AwaitingDecision<>(
                    id, pending(graph.store(), history), history.usage());
        }
        // Check everything before writing, so that a mistake doesn't end the run.
        String fingerprint = graph.fingerprint();
        if (!fingerprint.equals(history.fingerprint()) && !allowChangedAgent) {
            throw new ChangedAgentException(id);
        }
        Map<String, List<Decision>> forChildren =
                checkDecisions(graph, graph.store(), history, decisions);
        checkContent(graph, graph.store(), history);
        try (RunControl control = RunControl.resumed(graph.limits(), Prices.none(),
                cancellation, history.modelCalls(), history.usage(), history.cost())) {
            RunScope run = RunScope.resumed(id, history.size(), history.lastCallNumber(),
                    graph.name(), Identity.of(history.started()), control, graph.store(),
                    new EventSink(onEvent), graph.observer());
            GraphRun<S> graphRun = new GraphRun<>(
                    graph, run, history.steps(), forChildren, allowChangedAgent);
            return graphRun.execute(history.traces(),
                    () -> graphRun.reopen(history, fingerprint, decisions));
        }
    }

    /** Returns the result of a run that has already finished, as it was recorded. */
    private static <S extends Record> RunResult<S> ended(
            GraphDefinition<S> graph, RunId id, JournalEvent.RunFinished finished) {
        Usage usage = finished.usage();
        return switch (finished.status()) {
            case COMPLETED -> new RunResult.Completed<>(
                    id, graph.readState(finished.outputJson()), usage);
            case LIMIT_REACHED -> new RunResult.LimitReached<>(id, finished.limit().name(), usage);
            case CANCELLED -> new RunResult.Cancelled<>(id, usage);
            case FAILED, AWAITING_DECISION -> throw new AgentException(
                    id, "The run failed: " + finished.error(), null);
        };
    }

    /**
     * Continues a graph run that a call of another run started.
     *
     * @param decisions about the graph's own steps, or about the runs of the agents it runs
     */
    static <S extends Record> RunResult<S> resumeNested(
            GraphDefinition<S> graph,
            RunId id,
            List<Decision> decisions,
            boolean allowChangedAgent,
            CallScope caller) {
        RunStore store = caller.run().journal().store();
        GraphHistory history = GraphHistory.read(store, id);
        if (history.finished() != null) {
            return ended(graph, id, history.finished());
        }
        if (history.isPaused() && decisions.isEmpty()) {
            return new RunResult.AwaitingDecision<>(
                    id, pending(store, history), history.usage());
        }
        String fingerprint = graph.fingerprint();
        if (!fingerprint.equals(history.fingerprint()) && !allowChangedAgent) {
            throw new ChangedAgentException(id);
        }
        Map<String, List<Decision>> forChildren =
                checkDecisions(graph, store, history, decisions);
        try (RunControl control = caller.run().control().childResumed(graph.limits(),
                Prices.none(), history.modelCalls(), history.usage(), history.cost())) {
            RunScope run = RunScope.nestedResumed(id, history.size(), history.lastCallNumber(),
                    graph.name(), Identity.of(history.started()), control, caller);
            GraphRun<S> graphRun = new GraphRun<>(
                    graph, run, history.steps(), forChildren, allowChangedAgent);
            return graphRun.execute(history.traces(),
                    () -> graphRun.reopen(history, fingerprint, decisions));
        }
    }

    /** Checks decisions for a nested graph run, before the run that started it writes. */
    static void checkNestedDecisions(
            GraphDefinition<?> graph, RunStore store, RunId id, List<Decision> decisions) {
        checkDecisions(graph, store, GraphHistory.read(store, id), decisions);
    }

    /** Checks what the unfinished agents of a nested graph run saved. */
    static void checkNestedContent(GraphDefinition<?> graph, RunStore store, RunId id) {
        if (store.exists(id)) {
            checkContent(graph, store, GraphHistory.read(store, id));
        }
    }

    private static void checkContent(
            GraphDefinition<?> graph, RunStore store, GraphHistory history) {
        if (history.finished() != null) {
            return;
        }
        for (StepState step : history.steps().values()) {
            if (step.finished() == null && step.childRunId() != null
                    && graph.nodes().get(step.node()) instanceof GraphNode.AgentCall<?, ?> call) {
                AgentRun.checkNestedContent(call.agent(), store, new RunId(step.childRunId()));
            }
        }
    }

    /** The calls a paused graph run waits for, including those of the runs it started. */
    static List<PendingDecision> pendingIn(RunStore store, GraphHistory history) {
        return history.isPaused() ? pending(store, history) : List.of();
    }

    /** The graph's own steps that wait for a decision, then those of the agents it runs. */
    private static List<PendingDecision> pending(RunStore store, GraphHistory history) {
        String name = history.started().graphName();
        List<PendingDecision> pending = new ArrayList<>();
        for (StepState step : history.steps().values()) {
            if (step.isAwaiting()) {
                pending.add(step.pending(name));
            } else if (step.finished() == null && step.childRunId() != null) {
                pending.addAll(RunHistory.pendingIn(store, new RunId(step.childRunId())));
            }
        }
        return pending;
    }

    /** Returns the decisions for the agents' runs, by run. */
    private static Map<String, List<Decision>> checkDecisions(GraphDefinition<?> graph,
            RunStore store, GraphHistory history, List<Decision> decisions) {
        Map<String, StepState> own = new HashMap<>();
        Map<String, StepState> nested = new HashMap<>();
        for (StepState step : history.steps().values()) {
            if (step.isAwaiting()) {
                own.put(step.callId(), step);
            } else if (step.finished() == null && step.childRunId() != null) {
                RunId child = new RunId(step.childRunId());
                RunHistory.pendingIn(store, child)
                        .forEach(call -> nested.put(call.callId(), step));
            }
        }
        Set<String> decided = new HashSet<>();
        Map<String, List<Decision>> forChildren = new LinkedHashMap<>();
        for (Decision decision : decisions) {
            String callId = decision.callId();
            StepState step = own.containsKey(callId) ? own.get(callId) : nested.get(callId);
            if (step == null || !decided.add(callId)) {
                throw new IllegalArgumentException("Call " + callId + " of run " + history.id()
                        + " is not waiting for a decision, or has two");
            }
            if (own.containsKey(callId)) {
                checkReplacement(graph, decision);
            } else {
                forChildren.computeIfAbsent(step.childRunId(), id -> new ArrayList<>())
                        .add(decision);
            }
        }
        forChildren.forEach((child, childDecisions) -> {
            GraphNode<?> node = graph.nodes().get(nested.get(
                    childDecisions.getFirst().callId()).node());
            if (!(node instanceof GraphNode.AgentCall<?, ?> call)) {
                throw new IllegalArgumentException("Node " + node.name() + " is not an agent");
            }
            AgentRun.checkNestedDecisions(
                    call.agent(), store, new RunId(child), childDecisions);
        });
        return forChildren;
    }

    private static void checkReplacement(GraphDefinition<?> graph, Decision decision) {
        if (decision.outcome() != Decision.Outcome.ARGUMENTS_REPLACED) {
            return;
        }
        try {
            graph.readState(decision.argumentsJson());
        } catch (InvalidJsonException e) {
            throw new IllegalArgumentException(
                    "The replacement state is not valid: " + e.getMessage(), e);
        }
    }

    /**
     * Runs the segment and records how it ended.
     *
     * @param opening writes the start of the segment and returns the graph's first state
     */
    private RunResult<S> execute(List<TraceRef> earlierTraces, Supplier<S> opening) {
        CallScope caller = run.caller();
        run.observe(Observed.segment(run.observer(), new Segment(run.runId(), graph.name(),
                caller == null
                        ? null
                        : Observed.unwrap(caller.run().toolObservation(caller.callId())),
                earlierTraces)));
        try {
            S input = opening.get();
            return switch (runFlow("", graph.start(), input, List.of())) {
                case Flow.Ended<S> ended -> {
                    finish(RunStatus.COMPLETED, Json.write(ended.state()), null, null);
                    yield new RunResult.Completed<>(
                            run.runId(), ended.state(), run.control().usage());
                }
                case Flow.Waiting<S> waiting -> pause(waiting.pending());
            };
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
        } catch (RuntimeException e) {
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

    private S begin(S input) {
        CallScope caller = run.caller();
        run.journal().append(run.opening(new JournalEvent.GraphStarted(
                graph.name(),
                graph.fingerprint(),
                caller == null ? null : caller.runId().value(),
                caller == null ? null : caller.callId(),
                Json.write(input),
                run.user(),
                run.tenant())));
        run.events().runStarted(graph.name(), false);
        return input;
    }

    private S reopen(GraphHistory history, String fingerprint, List<Decision> decisions) {
        List<JournalEvent> opening = run.opening(new JournalEvent.RunResumed(fingerprint, null));
        Map<String, StepState> byCallId = new HashMap<>();
        steps.values().forEach(step -> byCallId.put(step.callId(), step));
        for (Decision decision : decisions) {
            StepState step = byCallId.get(decision.callId());
            if (step == null || !step.isAwaiting()) {
                // A tool call of an agent's run, which that run records.
                continue;
            }
            JournalEvent.DecisionMade made = new JournalEvent.DecisionMade(decision.callId(),
                    decision.outcome(), decision.decidedBy(), decision.reason(),
                    decision.argumentsJson());
            opening.add(made);
            step.decided(made);
        }
        run.journal().append(opening);
        run.events().runStarted(graph.name(), true);
        return graph.readState(history.started().stateJson());
    }

    /**
     * Visits nodes from {@code node} until the flow ends or a step waits.
     *
     * @param path the parallel step and branch this flow belongs to, or empty for the graph
     * @param causes the steps that led to {@code node}
     */
    private Flow<S> runFlow(String path, String node, S state, List<String> causes)
            throws InterruptedException {
        int index = 0;
        S current = state;
        List<String> leadingTo = causes;
        String next = node;
        while (!next.equals(GraphDefinition.END)) {
            String stepPath = (path.isEmpty() ? "" : path + "/") + index++ + ":" + next;
            switch (visit(stepPath, graph.nodes().get(next), current, leadingTo)) {
                case Visit.Waiting<S> waiting -> {
                    return new Flow.Waiting<>(waiting.pending());
                }
                case Visit.Done<S> done -> {
                    current = done.state();
                    next = done.step().finished().next();
                    leadingTo = done.step().causesOfNext();
                }
            }
        }
        return new Flow.Ended<>(current, leadingTo);
    }

    private Visit<S> visit(String path, GraphNode<S> node, S state, List<String> causes)
            throws InterruptedException {
        StepState step = steps.get(path);
        if (step == null) {
            step = request(path, node, state, causes);
        }
        if (step.finished() != null) {
            return new Visit.Done<>(step, graph.readState(step.finished().stateJson()));
        }
        JournalEvent.DecisionMade decision = step.decision();
        if (decision != null) {
            return switch (decision.outcome()) {
                case REJECTED -> skip(step, node);
                case APPROVED -> execute(path, node, step, step.stateJson());
                case ARGUMENTS_REPLACED -> execute(path, node, step, decision.argumentsJson());
            };
        }
        if (step.startedStateJson() != null) {
            // The step was running when the run stopped.
            return node instanceof GraphNode.Step<S> && step.effect() == ToolEffect.SIDE_EFFECT
                    ? waitFor(step, PendingDecision.Reason.OUTCOME_UNKNOWN)
                    : execute(path, node, step, step.startedStateJson());
        }
        if (graph.requiresApproval(node.name())) {
            return waitFor(step, PendingDecision.Reason.APPROVAL_REQUIRED);
        }
        return execute(path, node, step, step.stateJson());
    }

    private StepState request(String path, GraphNode<S> node, S state, List<String> causes) {
        run.control().checkStopped();
        int count = stepCount.incrementAndGet();
        if (graph.maxSteps() > 0 && count > graph.maxSteps()) {
            run.control().reachLimit(Limit.STEPS, graph.maxSteps(), graph.maxSteps());
            run.control().checkStopped();
        }
        String callId = run.newCall().callId();
        String stateJson = Json.write(state);
        run.journal().append(new JournalEvent.StepRequested(
                callId, path, node.name(), causes, node.effect(), stateJson));
        StepState step = new StepState(callId, node.name(), node.effect(), stateJson);
        steps.put(path, step);
        return step;
    }

    private Visit<S> waitFor(StepState step, PendingDecision.Reason reason) {
        if (!step.isAwaiting()) {
            run.journal().append(new JournalEvent.DecisionRequested(step.callId(), reason));
            step.awaiting(reason);
        }
        PendingDecision pending = step.pending(graph.name());
        run.events().decisionRequested(null, pending);
        return new Visit.Waiting<>(List.of(pending));
    }

    /** Skips a rejected step: the graph goes on with the state the step would have received. */
    private Visit<S> skip(StepState step, GraphNode<S> node) {
        return finishStep(step, node, graph.readState(step.stateJson()), null);
    }

    private Visit<S> execute(String path, GraphNode<S> node, StepState step, String stateJson)
            throws InterruptedException {
        boolean firstStart = step.startedStateJson() == null;
        if (firstStart || node instanceof GraphNode.Step<S>) {
            // A step's start is saved before it runs, so that a crash can't hide its effect.
            run.journal().append(new JournalEvent.StepStarted(step.callId(), stateJson));
            step.started(stateJson);
        }
        S state = graph.readState(stateJson);
        CallScope call = run.call(step.callId());
        run.events().stepStarted(step.callId(), node.name());
        ToolCallObservation observed = run.observation().toolCallStarted(step.callId(),
                new Part.ToolCall(step.callId(), node.name(), stateJson, null), node.effect());
        run.toolCallObserved(step.callId(), observed);
        Throwable failure = null;
        Visit<S> visit = null;
        ToolCallObservation.Scope current = observed.makeCurrent();
        try {
            visit = switch (node) {
                case GraphNode.Step<S> plain ->
                        finishStep(step, node, runStep(plain, state, call), null);
                case GraphNode.AgentCall<S, ?> agent -> callAgent(agent, step, state, call);
                case GraphNode.Parallel<S> parallel -> runBranches(path, parallel, step, state);
            };
            return visit;
        } catch (OutcomeUnknownException e) {
            // Only from a side-effect step: as if the run had stopped while it was running.
            failure = e;
            return waitFor(step, PendingDecision.Reason.OUTCOME_UNKNOWN);
        } catch (RuntimeException | Error | InterruptedException e) {
            failure = e;
            throw e;
        } finally {
            current.close();
            observed.ended(visit instanceof Visit.Done<S> done
                    ? ToolOutput.of(done.step().finished().stateJson())
                    : null, failure);
            run.toolCallEnded(step.callId());
        }
    }

    private S runStep(GraphNode.Step<S> node, S state, CallScope call) {
        try {
            return Objects.requireNonNull(
                    Interruptible.run(run.cancellation(), () -> node.function().apply(state, call)),
                    "the step returned no state");
        } catch (RunStopped e) {
            throw e;
        } catch (Exception e) {
            // An interrupted step usually throws, which is not a failure of the step.
            run.control().checkStopped();
            if (e instanceof OutcomeUnknownException unknown
                    && node.effect() == ToolEffect.SIDE_EFFECT) {
                throw unknown;
            }
            throw stepFailed(call.callId(), node.name(), e);
        }
    }

    private <O> Visit<S> callAgent(
            GraphNode.AgentCall<S, O> node, StepState step, S state, CallScope call) {
        String child = step.childRunId();
        RunResult<O> result;
        try {
            result = child != null && run.journal().store().exists(new RunId(child))
                    ? AgentRun.resumeNested(node.agent(), new RunId(child),
                            childDecisions.getOrDefault(child, List.of()), allowChangedAgent, call)
                    : AgentRun.startNested(node.agent(), node.input().apply(state), call);
        } catch (RunStopped | ConflictException e) {
            throw e;
        } catch (RuntimeException e) {
            run.control().checkStopped();
            throw stepFailed(call.callId(), node.name(), e);
        }
        if (child != null) {
            childDecisions.remove(child);
        }
        // A stop that also applies to the graph must not be reported as the agent's.
        run.control().checkStopped();
        return switch (result) {
            case RunResult.Completed<O> done -> {
                S next;
                try {
                    next = Objects.requireNonNull(node.output().apply(state, done.output()),
                            "the step returned no state");
                } catch (RuntimeException e) {
                    throw stepFailed(call.callId(), node.name(), e);
                }
                yield finishStep(step, node, next, null);
            }
            case RunResult.AwaitingDecision<O> waiting -> new Visit.Waiting<>(waiting.pending());
            case RunResult.LimitReached<O> stopped -> throw stepFailed(call.callId(), node.name(),
                    new IllegalStateException("agent " + node.agent().name()
                            + " reached its limit of " + stopped.limit()));
            case RunResult.Cancelled<O> cancelled -> throw stepFailed(call.callId(), node.name(),
                    new IllegalStateException("agent " + node.agent().name()
                            + " was cancelled"));
        };
    }

    /**
     * Runs every branch, each on its own virtual thread, and lets them all finish or wait before
     * the parallel step finishes or the graph pauses.
     */
    private Visit<S> runBranches(
            String path, GraphNode.Parallel<S> node, StepState step, S state)
            throws InterruptedException {
        // Only branches have a path with a slash in it.
        boolean inBranch = path.contains("/");
        if (inBranch) {
            branchSlots.leave();
        }
        List<FutureTask<Flow<S>>> tasks = new ArrayList<>();
        for (String branch : node.branches()) {
            FutureTask<Flow<S>> task = new FutureTask<>(() -> runBranch(
                    path + "/" + branch, branch, state, List.of(step.callId())));
            Thread.ofVirtual().name("langbraid-branch-" + branch).start(task);
            tasks.add(task);
        }
        Map<String, S> results = new LinkedHashMap<>();
        List<String> ends = new ArrayList<>();
        List<PendingDecision> pending = new ArrayList<>();
        RuntimeException failure = null;
        try {
            for (int i = 0; i < tasks.size(); i++) {
                try {
                    switch (await(tasks.get(i))) {
                        case Flow.Ended<S> ended -> {
                            results.put(node.branches().get(i), ended.state());
                            ends.addAll(ended.lastSteps());
                        }
                        case Flow.Waiting<S> waiting -> pending.addAll(waiting.pending());
                    }
                } catch (RuntimeException e) {
                    run.control().checkStopped();
                    // Let the other branches finish, so that the journal has their results.
                    failure = failure == null ? e : failure;
                }
            }
        } finally {
            if (inBranch) {
                branchSlots.enterAgain();
            }
        }
        if (failure != null) {
            throw failure;
        }
        if (!pending.isEmpty()) {
            return new Visit.Waiting<>(pending);
        }
        S joined;
        try {
            joined = Objects.requireNonNull(node.join().apply(state, results),
                    "the join returned no state");
        } catch (RuntimeException e) {
            throw stepFailed(step.callId(), node.name(), e);
        }
        return finishStep(step, node, joined, ends);
    }

    private Flow<S> runBranch(String path, String branch, S state, List<String> causes)
            throws InterruptedException {
        Interruptible.run(run.cancellation(), () -> {
            branchSlots.enter();
            return null;
        });
        try {
            return runFlow(path, branch, state, causes);
        } finally {
            branchSlots.leave();
        }
    }

    private Flow<S> await(FutureTask<Flow<S>> task) throws InterruptedException {
        return Interruptible.run(run.cancellation(), () -> {
            try {
                return task.get();
            } catch (ExecutionException e) {
                switch (e.getCause()) {
                    case RuntimeException cause -> throw cause;
                    case Error cause -> throw cause;
                    default -> throw new IllegalStateException(e.getCause());
                }
            }
        });
    }

    /** Records the new state and chooses where to go next. */
    private Visit<S> finishStep(
            StepState step, GraphNode<S> node, S state, List<String> branchEnds) {
        GraphExit<S> exit = graph.exit(node.name());
        String next = switch (exit) {
            case GraphExit.Edge<S> edge -> edge.to();
            case GraphExit.Route<S> route -> choose(step, node, route, state);
        };
        JournalEvent.StepFinished finished = new JournalEvent.StepFinished(
                step.callId(), Json.write(state), next, branchEnds,
                exit instanceof GraphExit.Route<S> route ? route.targets() : null);
        run.journal().append(finished);
        step.finished(finished);
        run.events().stepFinished(step.callId(), node.name(), next);
        return new Visit.Done<>(step, state);
    }

    private String choose(StepState step, GraphNode<S> node, GraphExit.Route<S> route, S state) {
        String next;
        try {
            next = route.choose().apply(state);
        } catch (RuntimeException e) {
            throw stepFailed(step.callId(), node.name(), e);
        }
        if (!route.targets().contains(next)) {
            throw stepFailed(step.callId(), node.name(), new IllegalStateException(
                    "its route chose " + next + ", which is not one of " + route.targets()));
        }
        return next;
    }

    private AgentException stepFailed(String callId, String node, Exception cause) {
        String error = "Step " + node + " failed: " + cause.getMessage();
        run.journal().append(new JournalEvent.StepFailed(callId, error));
        return new AgentException(run.runId(), error, cause);
    }

    private RunResult<S> pause(List<PendingDecision> pending) {
        Usage usage = run.control().usage();
        run.journal().append(new JournalEvent.RunPaused(usage, run.control().runCost()));
        run.events().runFinished(RunStatus.AWAITING_DECISION);
        run.observation().segmentEnded(RunStatus.AWAITING_DECISION, usage, null);
        return new RunResult.AwaitingDecision<>(run.runId(), pending, usage);
    }

    private RunResult<S> stopped() {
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

    private AgentException failed(RuntimeException cause) {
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
        run.journal().append(new JournalEvent.RunFinished(
                status, outputJson, error, limit, usage, run.control().runCost()));
        run.events().runFinished(status);
        if (status != RunStatus.FAILED) {
            run.observation().segmentEnded(status, usage, null);
        }
    }

    /** How a flow of visits ended. */
    private sealed interface Flow<S> {

        /** @param lastSteps what leads to whatever follows the flow */
        record Ended<S>(S state, List<String> lastSteps) implements Flow<S> {}

        record Waiting<S>(List<PendingDecision> pending) implements Flow<S> {}
    }

    /** How one visit to a node ended. */
    private sealed interface Visit<S> {

        record Done<S>(StepState step, S state) implements Visit<S> {}

        record Waiting<S>(List<PendingDecision> pending) implements Visit<S> {}
    }
}
