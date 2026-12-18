// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Lets one agent call another as a tool. */
public record AgentTool<T>(AgentDefinition<T> agent, ToolSpec spec) implements Tool {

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
    private static ToolEffect effectOf(AgentDefinition<?> agent) {
        boolean readOnly = agent.toolProviders().isEmpty() && agent.tools().stream()
                .allMatch(tool -> tool.spec().effect() == ToolEffect.READ_ONLY);
        return readOnly ? ToolEffect.READ_ONLY : ToolEffect.SIDE_EFFECT;
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("An agent tool can only be called by an agent");
        }
        String input = Json.parse(argumentsJson).get(INPUT).asText();
        RunResult<T> result = AgentRun.startNested(agent, input, caller);
        // A stop that also applies to the calling run must not be reported as a tool error.
        caller.run().control().checkStopped();
        return switch (result) {
            case RunResult.Completed<T> done -> ToolOutput.of(
                    done.output() instanceof String text ? text : Json.write(done.output()));
            case RunResult.LimitReached<T> stopped -> stopped(
                    "it reached its limit of " + stopped.limit().name().toLowerCase(Locale.ROOT));
            case RunResult.Cancelled<T> cancelled -> stopped("it was cancelled");
            // Agents that require approval can't be used as tools, so this doesn't happen yet.
            case RunResult.AwaitingDecision<T> waiting ->
                    throw new IllegalStateException("A nested run can't wait for a decision");
        };
    }

    private ToolOutput stopped(String reason) {
        return ToolOutput.error(agent.prompts().agentStopped(agent.name(), reason));
    }
}
