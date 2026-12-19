// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.Locale;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Lets an agent run a graph as a tool. The tool takes the graph's state and returns its last. */
public record GraphTool<S extends Record>(GraphDefinition<S> graph, ToolSpec spec)
        implements Tool {

    public static <S extends Record> GraphTool<S> of(
            GraphDefinition<S> graph, String description) {
        return new GraphTool<>(graph, new ToolSpec(
                graph.name(), description, graph.stateSchemaJson(), graph.effect()));
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("A graph tool can only be called by an agent");
        }
        S input = graph.readState(argumentsJson);
        RunResult<S> result = GraphRun.startNested(graph, input, caller);
        // A stop that also applies to the calling run must not be reported as a tool error.
        caller.run().control().checkStopped();
        return switch (result) {
            case RunResult.Completed<S> done -> ToolOutput.of(Json.write(done.output()));
            case RunResult.LimitReached<S> stopped -> stopped(
                    "it reached its limit of " + stopped.limit().name().toLowerCase(Locale.ROOT));
            case RunResult.Cancelled<S> cancelled -> stopped("it was cancelled");
            // Graphs that ask for decisions can't be used as tools, so this doesn't happen.
            case RunResult.AwaitingDecision<S> waiting ->
                    throw new IllegalStateException("A nested run can't wait for a decision");
        };
    }

    private ToolOutput stopped(String reason) {
        return ToolOutput.error(Prompts.DEFAULTS.agentStopped(graph.name(), reason));
    }
}
