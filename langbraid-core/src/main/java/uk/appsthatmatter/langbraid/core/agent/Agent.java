package uk.appsthatmatter.langbraid.core.agent;

import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentDefinition;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentRun;
import uk.appsthatmatter.langbraid.core.internal.engine.AgentTool;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.run.AgentException;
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

    /** Starts building an agent that answers with text. */
    public static AgentBuilder<String> builder(String name) {
        return new AgentBuilder<>(name);
    }

    public String name() {
        return definition.name();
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

    /** Runs the agent with extra settings. */
    public RunResult<T> run(String input, RunOptions options) {
        Objects.requireNonNull(input, "input");
        return AgentRun.start(definition, input, options.onEvent(), options.cancellation());
    }

    /**
     * Lets another agent call this one. The tool has this agent's name and takes one text input.
     * Its run is stored with the calling agent's runs.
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
