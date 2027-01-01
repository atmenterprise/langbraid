// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.server.internal.run.Target;

/** An agent or graph that is offered as a tool. */
public final class Offer {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final String AGENT_SCHEMA = """
            {"type": "object",
             "properties": {"input": {"type": "string", "description": "What to ask the agent"}},
             "required": ["input"],
             "additionalProperties": false}""";

    private final Target target;
    private final String description;
    private final String inputSchema;

    private Offer(Target target, String description, String inputSchema) {
        if (!NAME.matcher(target.name()).matches()) {
            throw new IllegalArgumentException("An MCP tool's name has 1 to 128 letters, digits,"
                    + " '_', '-' and '.', so " + target.name() + " can't be offered");
        }
        this.target = target;
        this.description = description;
        this.inputSchema = inputSchema;
    }

    /** @param description what the agent does, or null */
    public static Offer agent(Agent<?> agent, String description) {
        return new Offer(new Target.AgentTarget(agent), description, AGENT_SCHEMA);
    }

    /** @param description what the graph does, or null */
    public static <S extends Record> Offer graph(Graph<S> graph, String description) {
        return new Offer(new Target.GraphTarget<>(graph), description, graph.stateSchemaJson());
    }

    public String name() {
        return target.name();
    }

    Target target() {
        return target;
    }

    String description() {
        return description == null
                ? "Runs the " + target.kind() + " called " + target.name() + "."
                : description;
    }

    String inputSchema() {
        return inputSchema;
    }

    /** The input that the target takes, from a call's arguments. Null if there is none. */
    JsonNode input(JsonNode arguments) {
        return target instanceof Target.AgentTarget ? arguments.get("input") : arguments;
    }
}
