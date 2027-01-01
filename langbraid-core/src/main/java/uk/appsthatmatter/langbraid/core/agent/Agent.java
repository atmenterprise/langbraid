// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentDefinition;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentRun;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentTool;
import uk.appsthatmatter.langbraid.core.internal.engine.ContentStores;
import uk.appsthatmatter.langbraid.core.internal.engine.Identity;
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

/**
 * A model with instructions and tools. Agents are immutable and can run many times at once.
 *
 * <pre>{@code
 * Agent<String> agent = Agent.builder("helper")
 *         .model(model)
 *         .instructions("Answer briefly.")
 *         .tools(search)
 *         .build();
 * String answer = agent.call("How does archiving work?");
 * }</pre>
 *
 * @param <T> the type of the agent's answer
 */
public final class Agent<T> {

    private final AgentDefinition<T> definition;

    Agent(AgentDefinition<T> definition) {
        this.definition = definition;
    }

    AgentDefinition<T> definition() {
        return definition;
    }

    /** Starts building an agent that answers with text. */
    public static AgentBuilder<String> builder(String name) {
        return new AgentBuilder<>(name);
    }

    public String name() {
        return definition.name();
    }

    /** Where the agent's runs and conversations are kept, for example to delete them. */
    public RunStore store() {
        return definition.store();
    }

    /**
     * The content stores of this agent and of the agents it can call, for example to delete what
     * their runs saved. Agents that the application wrapped in a tool of its own are not found.
     */
    public List<ContentStore> contentStores() {
        return ContentStores.of(definition);
    }

    /**
     * Runs the agent and returns its answer.
     *
     * @throws IncompleteRunException if the run stops without an answer
     * @throws AgentException if the run fails
     */
    public T call(String input) {
        RunResult<T> result = run(input);
        if (result instanceof RunResult.Completed<T> completed) {
            return completed.output();
        }
        throw new IncompleteRunException(result);
    }

    /**
     * Runs the agent on the current thread and returns how the run ended.
     *
     * @throws AgentException if the run fails
     */
    public RunResult<T> run(String input) {
        return run(input, RunOptions.defaults());
    }

    /** Runs the agent and streams its progress. See {@link RunOptions#onEvent}. */
    public RunResult<T> run(String input, Consumer<RunEvent> onEvent) {
        return run(input, RunOptions.defaults().withEvents(onEvent));
    }

    /**
     * Runs the agent with extra settings.
     *
     * @throws ConflictException if the store already has a run with the chosen ID, or the
     *     conversation can't take the turn. See {@link RunOptions#withConversation}.
     * @throws AgentException if the run fails
     */
    public RunResult<T> run(String input, RunOptions options) {
        Objects.requireNonNull(input, "input");
        return AgentRun.start(definition, input, options.runId(),
                new Identity(options.user(), options.tenant()), options.conversation(),
                options.onEvent(), options.cancellation());
    }

    /**
     * Shows what a run is waiting for, or continues it after a crash. Nothing is written if the
     * run is waiting for decisions.
     *
     * @see #resume(RunId, List, RunOptions)
     */
    public RunResult<T> resume(RunId run) {
        return resume(run, List.of(), RunOptions.defaults());
    }

    /** Continues a paused run with these decisions. */
    public RunResult<T> resume(RunId run, List<Decision> decisions) {
        return resume(run, decisions, RunOptions.defaults());
    }

    /**
     * Continues a run that is waiting for decisions, or that stopped because its process ended.
     * It can be in another process, as long as it uses the same store. Earlier model calls and
     * finished tools are not repeated. The run keeps the user and tenant it started with.
     *
     * <p>A tool that was running when the process ended runs again only if it is read-only or
     * idempotent, with the same idempotency key. Otherwise nobody knows whether it took effect,
     * so the run waits for a person to decide.
     *
     * <p>If two processes resume the same run, the second to write to the journal gets a
     * {@link ConflictException} and stops. Don't resume a run that is still running. Resuming a
     * run that has finished returns its result again, or throws if it failed.
     *
     * <p>A turn of a conversation ends as cancelled if the options' cancellation is already
     * cancelled, even if it waits for decisions, so that the conversation can go on without it.
     *
     * @param decisions decisions about some or all of the pending calls. The run pauses again
     *     if any are left.
     * @throws IllegalArgumentException if the run is unknown, was started by another agent, or
     *     a decision doesn't match a pending call
     * @throws ChangedAgentException if the agent has changed and the options don't allow it
     * @throws AgentException if the run fails, or failed earlier
     */
    public RunResult<T> resume(RunId run, List<Decision> decisions, RunOptions options) {
        Objects.requireNonNull(run, "run");
        return AgentRun.resume(definition, run, List.copyOf(decisions),
                options.allowChangedAgent(), options.onEvent(), options.cancellation());
    }

    /**
     * Lets another agent call this one. The tool has this agent's name and takes one text input.
     * Its run is stored with the calling agent's runs, and reported to the calling agent's
     * observer.
     *
     * <p>If this agent's run pauses for a decision, the calling run pauses too. Its pending
     * decisions include this agent's, and resuming it with decisions for them resumes this
     * agent's run.
     */
    public Tool asTool(String description) {
        return AgentTool.of(definition, description);
    }

    /**
     * Exports a run from this agent's store.
     *
     * @throws IllegalArgumentException if the store doesn't have the run
     */
    public RunRecord runRecord(RunId run) {
        return new RunRecordExporter(definition.store()).export(run);
    }
}
