// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphDefinition;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphExit;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphNode;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/**
 * Configures a {@link Graph}. Every node needs exactly one edge or route, even if it only leads
 * to {@link Graph#END}.
 *
 * @param <S> the graph's state
 */
public final class GraphBuilder<S extends Record> {

    private final String name;
    private final Class<S> stateType;
    private final List<GraphNode<S>> nodes = new ArrayList<>();
    private final Map<String, GraphExit<S>> exits = new HashMap<>();
    private final Set<String> approvalRequired = new LinkedHashSet<>();
    private String start;
    private int maxSteps;
    private int maxParallelBranches;
    private Limits limits = Limits.defaults();
    private RunObserver observer = RunObserver.NONE;
    private RunStore store;

    GraphBuilder(String name, Class<S> stateType) {
        this.name = Objects.requireNonNull(name, "name");
        this.stateType = Objects.requireNonNull(stateType, "stateType");
    }

    /**
     * Adds a step that computes the next state.
     *
     * @param effect what may happen if the step runs twice with the same state. After a crash,
     *     a step that was running runs again only if it is read-only or idempotent.
     */
    public GraphBuilder<S> step(String name, ToolEffect effect, Function<S, S> function) {
        Objects.requireNonNull(function, "function");
        return step(name, effect, (state, context) -> function.apply(state));
    }

    /** Adds a step that also receives its call's context, with an idempotency key. */
    public GraphBuilder<S> step(String name, ToolEffect effect, Graph.Step<S> function) {
        Objects.requireNonNull(function, "function");
        nodes.add(new GraphNode.Step<>(name, effect, function::apply));
        return this;
    }

    /**
     * Adds a node that runs an agent. Its run is stored with the graph's runs and reported to
     * the graph's observer, so the agent's own store and observer are not used.
     *
     * @param input what the agent is asked, from the state
     * @param output the next state, from the state and the agent's answer
     */
    public <O> GraphBuilder<S> agent(
            String name, Agent<O> agent, Function<S, String> input, BiFunction<S, O, S> output) {
        nodes.add(new GraphNode.AgentCall<>(name, agent.definition(), input, output));
        return this;
    }

    /**
     * Adds a node that runs branches at the same time, each starting at one of {@code branches}
     * with this node's state. A branch ends when it reaches {@link Graph#END}. Then the join
     * combines the branches' final states into this node's new state, and the graph follows
     * this node's edge or route.
     */
    public GraphBuilder<S> parallel(String name, Graph.Join<S> join, String... branches) {
        Objects.requireNonNull(join, "join");
        nodes.add(new GraphNode.Parallel<>(name, List.of(branches), join::join));
        return this;
    }

    public GraphBuilder<S> start(String node) {
        start = Objects.requireNonNull(node, "node");
        return this;
    }

    /** Always goes from one node to another, or to {@link Graph#END}. */
    public GraphBuilder<S> edge(String from, String to) {
        return exit(from, new GraphExit.Edge<>(to));
    }

    /**
     * Lets a node choose where to go next from its new state.
     *
     * @param targets every node the route may choose, including {@link Graph#END} if it may end
     *     the graph. Any other choice fails the run.
     */
    public GraphBuilder<S> route(String from, Graph.Route<S> route, String... targets) {
        Objects.requireNonNull(route, "route");
        return exit(from, new GraphExit.Route<>(route::next, List.of(targets)));
    }

    /** Pauses the run before these nodes run, until a person decides. */
    public GraphBuilder<S> requireApproval(String... nodeNames) {
        approvalRequired.addAll(List.of(nodeNames));
        return this;
    }

    /**
     * The most steps a run may take, counting each visit to a node. Required if the graph has a
     * loop. A run that reaches it ends with {@code Limit.STEPS}.
     */
    public GraphBuilder<S> maxSteps(int value) {
        if (value < 1) {
            throw new IllegalArgumentException("maxSteps must be positive");
        }
        maxSteps = value;
        return this;
    }

    /**
     * The most branches of parallel nodes that one run may run at once. Others wait for their
     * turn, which counts towards the run's {@code maxDuration}. A branch that is waiting for
     * branches of its own doesn't count. There is no limit by default, and changing it doesn't
     * stop earlier runs from resuming.
     */
    public GraphBuilder<S> maxParallelBranches(int value) {
        if (value < 1) {
            throw new IllegalArgumentException("maxParallelBranches must be positive");
        }
        maxParallelBranches = value;
        return this;
    }

    /** Limits for the whole run, including the agents it runs. */
    public GraphBuilder<S> limits(Limits value) {
        limits = Objects.requireNonNull(value, "limits");
        return this;
    }

    /** Receives what happens in runs, for telemetry. Steps are reported as tool calls. */
    public GraphBuilder<S> observer(RunObserver value) {
        observer = Objects.requireNonNull(value, "observer");
        return this;
    }

    /** Where to keep journals. By default the graph keeps its latest runs in memory. */
    public GraphBuilder<S> store(RunStore value) {
        store = Objects.requireNonNull(value, "store");
        return this;
    }

    /**
     * Checks the graph and creates it.
     *
     * @throws IllegalArgumentException if a node or target is missing, a node can't be reached,
     *     a node has no edge, or the graph has a loop but no step limit
     */
    public Graph<S> build() {
        return new Graph<>(new GraphDefinition<>(
                name,
                stateType,
                nodes,
                start,
                exits,
                approvalRequired,
                maxSteps,
                maxParallelBranches,
                limits,
                observer,
                store == null ? new InMemoryRunStore() : store));
    }

    private GraphBuilder<S> exit(String from, GraphExit<S> exit) {
        Objects.requireNonNull(from, "from");
        if (exits.putIfAbsent(from, exit) != null) {
            throw new IllegalArgumentException("Node " + from + " already has an edge or route");
        }
        return this;
    }
}
