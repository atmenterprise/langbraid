// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonType;
import uk.appsthatmatter.langbraid.core.internal.schema.JsonTypes;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** A graph's complete, checked configuration. */
public final class GraphDefinition<S extends Record> {

    /** The target that ends the graph, or a parallel branch. */
    public static final String END = "END";

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");

    private final String name;
    private final Class<S> stateType;
    private final JsonType stateJson;
    private final Map<String, GraphNode<S>> nodes;
    private final String start;
    private final Map<String, GraphExit<S>> exits;
    private final Set<String> approvalRequired;
    private final int maxSteps;
    private final int maxParallelBranches;
    private final Limits limits;
    private final RunObserver observer;
    private final RunStore store;

    /**
     * @param maxSteps the most steps a run may take, or 0 for no limit
     * @param maxParallelBranches the most branches a run may run at once, or 0 for no limit
     * @throws IllegalArgumentException if the state type is not supported, or the graph is not
     *     valid
     */
    public GraphDefinition(
            String name,
            Class<S> stateType,
            Collection<GraphNode<S>> nodes,
            String start,
            Map<String, GraphExit<S>> exits,
            Set<String> approvalRequired,
            int maxSteps,
            int maxParallelBranches,
            Limits limits,
            RunObserver observer,
            RunStore store) {
        this.name = name;
        this.stateType = stateType;
        this.stateJson = JsonTypes.of(stateType);
        Map<String, GraphNode<S>> byName = new LinkedHashMap<>();
        nodes.forEach(node -> byName.put(node.name(), node));
        this.nodes = Collections.unmodifiableMap(byName);
        this.start = start;
        this.exits = Map.copyOf(exits);
        this.approvalRequired = Set.copyOf(approvalRequired);
        this.maxSteps = maxSteps;
        this.maxParallelBranches = maxParallelBranches;
        this.limits = limits;
        this.observer = observer;
        this.store = store;
        check(nodes.size());
    }

    public String name() {
        return name;
    }

    public Class<S> stateType() {
        return stateType;
    }

    /** In the order they were added. */
    public Map<String, GraphNode<S>> nodes() {
        return nodes;
    }

    public String start() {
        return start;
    }

    public GraphExit<S> exit(String node) {
        return exits.get(node);
    }

    public boolean requiresApproval(String node) {
        return approvalRequired.contains(node);
    }

    public int maxSteps() {
        return maxSteps;
    }

    /** The most branches a run may run at once, or 0 for no limit. */
    int maxParallelBranches() {
        return maxParallelBranches;
    }

    public Limits limits() {
        return limits;
    }

    public RunObserver observer() {
        return observer;
    }

    public RunStore store() {
        return store;
    }

    /** Whether a run can pause for a person's decision without a crash. */
    public boolean asksForDecisions() {
        return !approvalRequired.isEmpty() || nodes.values().stream()
                .anyMatch(node -> node instanceof GraphNode.AgentCall<S, ?> call
                        && call.requiresApproval());
    }

    /** The least safe effect of any node, as the graph would have if it ran twice. */
    public ToolEffect effect() {
        boolean readOnly = nodes.values().stream()
                .allMatch(node -> node.effect() == ToolEffect.READ_ONLY);
        // A repeated run uses new idempotency keys, so only read-only graphs are safe to repeat.
        return readOnly ? ToolEffect.READ_ONLY : ToolEffect.SIDE_EFFECT;
    }

    public S readState(String json) {
        return stateType.cast(stateJson.read(Json.parse(json), ""));
    }

    public String stateSchemaJson() {
        return Json.write(stateJson.schema());
    }

    /** Identifies the graph's structure, to detect changes between runs. */
    String fingerprint() {
        List<Object> described = new ArrayList<>();
        for (GraphNode<S> node : nodes.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", node.name());
            item.put("kind", node.getClass().getSimpleName());
            item.put("effect", node.effect());
            switch (node) {
                case GraphNode.AgentCall<S, ?> call -> item.put("agent", call.agent().name());
                case GraphNode.Parallel<S> parallel -> item.put("branches", parallel.branches());
                case GraphNode.Step<S> step -> { }
            }
            GraphExit<S> exit = exits.get(node.name());
            item.put("route", exit instanceof GraphExit.Route<S>);
            item.put("targets", exit.targets());
            item.put("approval", approvalRequired.contains(node.name()));
            described.add(item);
        }
        return Fingerprint.of(List.of(name, start, described, stateJson.schema()));
    }

    private void check(int added) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("A graph needs a name");
        }
        if (maxSteps < 0) {
            throw new IllegalArgumentException("maxSteps must not be negative");
        }
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("Graph " + name + " has no nodes");
        }
        if (nodes.size() != added) {
            throw new IllegalArgumentException("Graph " + name + " has two nodes with one name");
        }
        for (String node : nodes.keySet()) {
            if (!NAME.matcher(node).matches() || node.equals(END)) {
                throw new IllegalArgumentException("Node name " + node + " is not allowed. Use"
                        + " letters, digits, _ and -, start with a letter, and don't use " + END);
            }
        }
        if (start == null) {
            throw new IllegalArgumentException("Graph " + name + " needs a start node");
        }
        checkNode(start, "The start node");
        for (String node : exits.keySet()) {
            checkNode(node, "An edge starts at " + node + ", but that");
        }
        for (GraphNode<S> node : nodes.values()) {
            checkExit(node.name());
            if (node instanceof GraphNode.Parallel<S> parallel) {
                checkBranches(parallel);
            }
        }
        for (String node : approvalRequired) {
            checkNode(node, "Approval is required for " + node + ", but that");
            if (nodes.get(node) instanceof GraphNode.Parallel<S>) {
                throw new IllegalArgumentException("Parallel node " + node + " can't require"
                        + " approval. Require it for the nodes in its branches instead.");
            }
        }
        Set<String> reached = reachable();
        List<String> unreached = nodes.keySet().stream()
                .filter(node -> !reached.contains(node))
                .toList();
        if (!unreached.isEmpty()) {
            throw new IllegalArgumentException("Graph " + name + " can never reach " + unreached);
        }
        if (maxSteps == 0 && hasLoop()) {
            throw new IllegalArgumentException("Graph " + name + " has a loop, so it needs a step"
                    + " limit. Set one with maxSteps.");
        }
    }

    private void checkNode(String node, String subject) {
        if (!nodes.containsKey(node)) {
            throw new IllegalArgumentException(subject + " is not a node of graph " + name);
        }
    }

    private void checkExit(String node) {
        GraphExit<S> exit = exits.get(node);
        if (exit == null) {
            throw new IllegalArgumentException("Node " + node + " has no edge or route. Add"
                    + " edge(\"" + node + "\", Graph.END) if the graph ends there.");
        }
        if (exit.targets().isEmpty()) {
            throw new IllegalArgumentException("The route from " + node + " has no targets");
        }
        if (new HashSet<>(exit.targets()).size() != exit.targets().size()) {
            throw new IllegalArgumentException("The route from " + node + " lists a target twice");
        }
        for (String target : exit.targets()) {
            if (!target.equals(END)) {
                checkNode(target, "Node " + node + " leads to " + target + ", which");
            }
        }
    }

    private void checkBranches(GraphNode.Parallel<S> parallel) {
        List<String> branches = parallel.branches();
        if (branches.size() < 2 || new HashSet<>(branches).size() != branches.size()) {
            throw new IllegalArgumentException("Parallel node " + parallel.name()
                    + " needs at least two different branches");
        }
        for (String branch : branches) {
            checkNode(branch, "Parallel node " + parallel.name() + " starts a branch at "
                    + branch + ", which");
        }
    }

    /** Where each node can lead: its exits and, for a parallel node, its branches. */
    private Map<String, Set<String>> successors() {
        Map<String, Set<String>> next = new HashMap<>();
        for (GraphNode<S> node : nodes.values()) {
            Set<String> targets = new LinkedHashSet<>();
            if (node instanceof GraphNode.Parallel<S> parallel) {
                targets.addAll(parallel.branches());
            }
            exits.get(node.name()).targets().stream()
                    .filter(target -> !target.equals(END))
                    .forEach(targets::add);
            next.put(node.name(), targets);
        }
        return next;
    }

    private Set<String> reachable() {
        Map<String, Set<String>> next = successors();
        Set<String> reached = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>(List.of(start));
        while (!pending.isEmpty()) {
            String node = pending.pop();
            if (reached.add(node)) {
                pending.addAll(next.get(node));
            }
        }
        return reached;
    }

    private boolean hasLoop() {
        Map<String, Set<String>> next = successors();
        Set<String> done = new HashSet<>();
        Set<String> visiting = new HashSet<>();
        for (String node : nodes.keySet()) {
            if (loopsFrom(node, next, visiting, done)) {
                return true;
            }
        }
        return false;
    }

    private static boolean loopsFrom(
            String node, Map<String, Set<String>> next, Set<String> visiting, Set<String> done) {
        if (done.contains(node)) {
            return false;
        }
        if (!visiting.add(node)) {
            return true;
        }
        for (String target : next.get(node)) {
            if (loopsFrom(target, next, visiting, done)) {
                return true;
            }
        }
        visiting.remove(node);
        done.add(node);
        return false;
    }
}
