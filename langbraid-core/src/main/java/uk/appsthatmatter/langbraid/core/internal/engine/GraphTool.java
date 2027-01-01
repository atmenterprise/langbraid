// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Lets an agent run a graph as a tool. The tool takes the graph's state and returns its last. */
public record GraphTool<S extends Record>(GraphDefinition<S> graph, ToolSpec spec)
        implements NestedRunTool {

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
        RunScope run = caller.run();
        String child = run.childRunOf(caller.callId());
        RunResult<S> result;
        if (child != null && run.journal().store().exists(new RunId(child))) {
            // An earlier segment started the graph, which may have paused or crashed since.
            result = GraphRun.resumeNested(graph, new RunId(child),
                    run.takeChildDecisions(child), run.allowsChangedAgent(), caller);
        } else {
            result = GraphRun.startNested(graph, graph.readState(argumentsJson), caller);
        }
        // A stop that also applies to the calling run must not be reported as a tool error.
        caller.run().control().checkStopped();
        return switch (result) {
            case RunResult.Completed<S> done -> ToolOutput.of(Json.write(done.output()));
            case RunResult.LimitReached<S> stopped -> stopped(
                    "it reached its limit of " + stopped.limit().name().toLowerCase(Locale.ROOT));
            case RunResult.Cancelled<S> cancelled -> stopped("it was cancelled");
            case RunResult.AwaitingDecision<S> waiting ->
                    throw new NestedRunWaiting(waiting.pending());
        };
    }

    @Override
    public void checkDecisions(RunStore store, RunId run, List<Decision> decisions) {
        GraphRun.checkNestedDecisions(graph, store, run, decisions);
    }

    @Override
    public void checkContent(RunStore store, RunId run) {
        GraphRun.checkNestedContent(graph, store, run);
    }

    private ToolOutput stopped(String reason) {
        return ToolOutput.error(Prompts.DEFAULTS.agentStopped(graph.name(), reason));
    }
}
