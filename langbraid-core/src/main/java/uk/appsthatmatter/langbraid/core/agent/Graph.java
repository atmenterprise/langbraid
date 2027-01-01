// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.engine.ContentStores;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphDefinition;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphDrawing;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphRun;
import uk.appsthatmatter.langbraid.core.internal.engine.GraphTool;
import uk.appsthatmatter.langbraid.core.internal.engine.Identity;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.IncompleteRunException;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;

/**
 * Agents and steps combined in a declared order. Every possible route is declared before the
 * graph runs, so it can be checked and drawn first. Graphs are immutable and can run many times
 * at once.
 *
 * <pre>{@code
 * Graph<Review> graph = Graph.builder("review", Review.class)
 *         .agent("write", writer, Review::prompt, Review::withDraft)
 *         .step("check", ToolEffect.READ_ONLY, review -> check(review))
 *         .start("write")
 *         .edge("write", "check")
 *         .route("check", review -> review.accepted() ? Graph.END : "write", "write", Graph.END)
 *         .maxSteps(10)
 *         .build();
 * Review done = graph.call(new Review("Archiving"));
 * }</pre>
 *
 * <p>A run keeps one journal for the whole graph, like an agent's run, and the agents it calls
 * are stored as runs called by it. It pauses and resumes like an agent's run: a step that
 * requires approval, or an agent that does, pauses the graph once its other parallel branches
 * have finished or paused too.
 *
 * @param <S> the graph's state: a record that each step replaces with a new one
 */
public final class Graph<S extends Record> {

    /** The target that ends the graph, or the parallel branch that reaches it. */
    public static final String END = GraphDefinition.END;

    private final GraphDefinition<S> definition;

    Graph(GraphDefinition<S> definition) {
        this.definition = definition;
    }

    /**
     * Starts building a graph.
     *
     * @param stateType a record whose fields have types that a tool's input could have
     */
    public static <S extends Record> GraphBuilder<S> builder(String name, Class<S> stateType) {
        return new GraphBuilder<>(name, stateType);
    }

    public String name() {
        return definition.name();
    }

    /** Where the graph's runs are kept, for example to delete them. */
    public RunStore store() {
        return definition.store();
    }

    /**
     * The content stores of this graph and of the agents it can call, for example to delete what
     * their runs saved. Agents that the application wrapped in a tool of its own are not found.
     */
    public List<ContentStore> contentStores() {
        return ContentStores.of(definition);
    }

    /**
     * Runs the graph and returns its final state.
     *
     * @throws IncompleteRunException if the run stops before the graph ends
     * @throws AgentException if the run fails
     */
    public S call(S input) {
        RunResult<S> result = run(input);
        if (result instanceof RunResult.Completed<S> completed) {
            return completed.output();
        }
        throw new IncompleteRunException(result);
    }

    /**
     * Runs the graph on the current thread and returns how the run ended. Parallel branches run
     * on their own virtual threads.
     *
     * @throws AgentException if a step or agent fails, or a route chooses an undeclared target
     */
    public RunResult<S> run(S input) {
        return run(input, RunOptions.defaults());
    }

    /** Runs the graph and streams its progress, and that of its agents. */
    public RunResult<S> run(S input, Consumer<RunEvent> onEvent) {
        return run(input, RunOptions.defaults().withEvents(onEvent));
    }

    /**
     * Runs the graph with extra settings.
     *
     * @throws IllegalArgumentException if the options have a conversation, because a graph has
     *     a state instead of messages to continue from
     */
    public RunResult<S> run(S input, RunOptions options) {
        Objects.requireNonNull(input, "input");
        if (options.conversation() != null) {
            throw new IllegalArgumentException("Graph " + name()
                    + " can't take part in a conversation. Only agents can.");
        }
        return GraphRun.start(definition, input, options.runId(),
                new Identity(options.user(), options.tenant()), options.onEvent(),
                options.cancellation());
    }

    /** Shows what a run is waiting for, or continues it after a crash. */
    public RunResult<S> resume(RunId run) {
        return resume(run, List.of(), RunOptions.defaults());
    }

    /** Continues a paused run with these decisions. */
    public RunResult<S> resume(RunId run, List<Decision> decisions) {
        return resume(run, decisions, RunOptions.defaults());
    }

    /**
     * Continues a run that is waiting for decisions, or that stopped because its process ended.
     * Steps that finished are not repeated: the graph follows the states and routes recorded
     * for them. The run keeps the user and tenant it started with.
     *
     * <p>A step that was running when the process ended runs again only if it is read-only or
     * idempotent, with the same idempotency key. Otherwise the run waits for a person to decide.
     * An agent that was running continues its own run, under the same rules for its tools.
     *
     * <p>A decision about a step can approve it, replace the state it receives, or reject it.
     * A rejected step is skipped: the graph follows its edge or route with the state the step
     * would have received. Decisions about an agent's tool calls are passed on to its run.
     *
     * @param decisions decisions about some or all of the pending calls. The run pauses again
     *     if any are left.
     * @throws IllegalArgumentException if the run is unknown, was not started by this graph, or
     *     a decision doesn't match a pending call
     * @throws ChangedAgentException if the graph has changed and the options don't allow it
     * @throws ConflictException if another process writes to the run first
     * @throws AgentException if the run fails, or failed earlier
     */
    public RunResult<S> resume(RunId run, List<Decision> decisions, RunOptions options) {
        Objects.requireNonNull(run, "run");
        return GraphRun.resume(definition, run, List.copyOf(decisions),
                options.allowChangedAgent(), options.onEvent(), options.cancellation());
    }

    /**
     * Lets an agent run this graph. The tool has the graph's name, takes the state as its input
     * and returns the final state. The run is stored with the calling agent's runs.
     *
     * <p>If the graph pauses for a decision, the calling run pauses too, and resuming it with
     * decisions for the graph's steps or agents resumes the graph.
     */
    public Tool asTool(String description) {
        return GraphTool.of(definition, description);
    }

    /**
     * Exports a run from this graph's store.
     *
     * @throws IllegalArgumentException if the store doesn't have the run
     */
    public RunRecord runRecord(RunId run) {
        return new RunRecordExporter(definition.store()).export(run);
    }

    /**
     * Reads a state of this graph from JSON, as an application that takes the input from
     * outside, such as a server, needs to.
     *
     * @throws IllegalArgumentException if it is not a valid state
     */
    public S readState(String json) {
        Objects.requireNonNull(json, "json");
        try {
            return definition.readState(json);
        } catch (InvalidJsonException e) {
            throw new IllegalArgumentException("Not a valid state: " + e.getMessage(), e);
        }
    }

    /** The JSON Schema of the graph's state. */
    public String stateSchemaJson() {
        return definition.stateSchemaJson();
    }

    /** The graph's nodes and edges, in the format of {@code spec/graph.schema.json}. */
    public String toJson() {
        return GraphDrawing.toJson(definition);
    }

    /** The graph as a Mermaid flowchart. */
    public String toMermaid() {
        return GraphDrawing.toMermaid(definition);
    }

    /**
     * The graph as a Mermaid flowchart, with how often a run visited each node, how its latest
     * visit ended, and which edges it took.
     */
    public String toMermaid(RunRecord run) {
        return GraphDrawing.toMermaid(definition, Json.parse(run.toJson()));
    }

    /** Work that a graph step does. */
    @FunctionalInterface
    public interface Step<S> {

        /**
         * Returns the next state. An exception fails the run.
         *
         * <p>The thread is interrupted if the run is stopped.
         *
         * @param context gives an idempotency key that stays the same if the step runs again
         */
        S apply(S state, ToolContext context) throws Exception;
    }

    /** Chooses where a graph goes next. */
    @FunctionalInterface
    public interface Route<S> {

        /** Returns one of the route's declared targets, or {@link Graph#END}. */
        String next(S state);
    }

    /** Combines the states of parallel branches. */
    @FunctionalInterface
    public interface Join<S> {

        /**
         * @param before the state that each branch received
         * @param branches each branch's final state, by its first node, in the declared order
         */
        S join(S before, Map<String, S> branches);
    }
}
