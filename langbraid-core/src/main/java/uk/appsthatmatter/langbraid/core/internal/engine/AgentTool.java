// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Lets one agent call another as a tool. */
public record AgentTool<T>(AgentDefinition<T> agent, ToolSpec spec) implements NestedRunTool {

    private static final String INPUT = "input";

    public static <T> AgentTool<T> of(AgentDefinition<T> agent, String description) {
        return new AgentTool<>(agent, new ToolSpec(
                agent.name(), description, Json.write(inputSchema()), effectOf(agent)));
    }

    private static ObjectNode inputSchema() {
        ObjectNode schema = Json.object().put("type", "object");
        schema.putObject("properties").putObject(INPUT).put("type", "string");
        schema.putArray("required").add(INPUT);
        return schema.put("additionalProperties", false);
    }

    /** An agent is only as safe to repeat as its least safe tool. */
    static ToolEffect effectOf(AgentDefinition<?> agent) {
        boolean readOnly = agent.toolProviders().isEmpty() && agent.allTools().stream()
                .allMatch(tool -> tool.spec().effect() == ToolEffect.READ_ONLY);
        return readOnly ? ToolEffect.READ_ONLY : ToolEffect.SIDE_EFFECT;
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("An agent tool can only be called by an agent");
        }
        RunScope run = caller.run();
        String child = run.childRunOf(caller.callId());
        RunResult<T> result;
        if (child != null && run.journal().store().exists(new RunId(child))) {
            // An earlier segment started the agent, which may have paused or crashed since.
            result = AgentRun.resumeNested(agent, new RunId(child),
                    run.takeChildDecisions(child), run.allowsChangedAgent(), caller);
        } else {
            String input = Json.parse(argumentsJson).get(INPUT).asText();
            result = AgentRun.startNested(agent, input, caller);
        }
        // A stop that also applies to the calling run must not be reported as a tool error.
        caller.run().control().checkStopped();
        return switch (result) {
            case RunResult.Completed<T> done -> ToolOutput.of(
                    done.output() instanceof String text ? text : Json.write(done.output()));
            case RunResult.LimitReached<T> stopped -> stopped(
                    "it reached its limit of " + stopped.limit().name().toLowerCase(Locale.ROOT));
            case RunResult.Cancelled<T> cancelled -> stopped("it was cancelled");
            case RunResult.AwaitingDecision<T> waiting -> throw new NestedRunWaiting(
                    waiting.pending());
        };
    }

    @Override
    public void checkDecisions(RunStore store, RunId run, List<Decision> decisions) {
        AgentRun.checkNestedDecisions(agent, store, run, decisions);
    }

    @Override
    public void checkContent(RunStore store, RunId run) {
        AgentRun.checkNestedContent(agent, store, run);
    }

    private ToolOutput stopped(String reason) {
        return ToolOutput.error(agent.prompts().agentStopped(agent.name(), reason));
    }
}
