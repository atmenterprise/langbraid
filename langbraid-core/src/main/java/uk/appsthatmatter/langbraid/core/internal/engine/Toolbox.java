package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** The tools available to one run. They stay the same until it ends. */
final class Toolbox {

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<ToolSpec> specs = new ArrayList<>();

    /** @throws IllegalArgumentException if two tools have the same name */
    Toolbox(AgentDefinition<?> agent, RunContext run) {
        agent.tools().forEach(this::add);
        for (ToolProvider provider : agent.toolProviders()) {
            provider.tools(run).forEach(this::add);
        }
        agent.output().tool(agent.prompts()).ifPresent(specs::add);
        ToolNames.check(specs);
    }

    private void add(Tool tool) {
        tools.put(tool.spec().name(), tool);
        specs.add(tool.spec());
    }

    /** What the model is told, including the tool that collects typed output if there is one. */
    List<ToolSpec> specs() {
        return specs;
    }

    List<String> names() {
        return List.copyOf(tools.keySet());
    }

    /** Returns the tool, or null if there is none with that name. */
    Tool find(String name) {
        return tools.get(name);
    }

    /** Returns the tool's effect, or the most cautious one if the tool is unknown. */
    ToolEffect effectOf(String name) {
        Tool tool = find(name);
        return tool == null ? ToolEffect.SIDE_EFFECT : tool.spec().effect();
    }
}
