// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.internal.schema.SchemaValidator;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * The tools available to one run. Those of the agent's definition stay the same until it ends.
 * Others, such as those of a skill, can be added to them while it runs, and are never removed.
 * If the agent has a tool selector, that includes its own tools and those of its providers.
 */
final class Toolbox {

    /** Those that the model can call now. */
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<ToolSpec> specs = new ArrayList<>();
    /** Every tool that can be added during the run, by name. */
    private final Map<String, Tool> addable = new LinkedHashMap<>();
    /** The skill that an addable tool belongs to, by the tool's name. */
    private final Map<String, String> skillOf = new LinkedHashMap<>();
    /** The addable tools that the selector can choose, or null if there is no selector. */
    private final List<ToolSpec> selectable;
    /** What was added, in order. */
    private final List<ToolSpec> added = new ArrayList<>();

    /** @throws IllegalArgumentException if two tools have the same name */
    Toolbox(AgentDefinition<?> agent, RunContext run) {
        List<Tool> own = new ArrayList<>(agent.tools());
        for (ToolProvider provider : agent.toolProviders()) {
            own.addAll(provider.tools(run));
        }
        checkReserved(own);
        selectable = agent.toolSelector() == null ? null : new ArrayList<>();
        for (Tool tool : own) {
            String name = tool.spec().name();
            if (selectable == null || isBuiltIn(tool) || agent.alwaysOffered().contains(name)) {
                tools.put(name, tool);
                specs.add(tool.spec());
            } else {
                addable.put(name, tool);
                selectable.add(tool.spec());
            }
        }
        agent.output().tool(agent.prompts()).ifPresent(specs::add);
        List<ToolSpec> all = new ArrayList<>(specs);
        all.addAll(selectable());
        for (Skill skill : agent.skillList()) {
            for (Tool tool : skill.tools()) {
                addable.put(tool.spec().name(), tool);
                skillOf.put(tool.spec().name(), skill.name());
                all.add(tool.spec());
            }
        }
        ToolNames.check(all);
        Map<String, Tool> known = new LinkedHashMap<>(tools);
        known.putAll(addable);
        agent.toolGuards().check(known, true);
        for (String required : agent.approvalRequired()) {
            if (!known.containsKey(required)) {
                throw new IllegalArgumentException(
                        "Approval is required for " + required + ", but there is no such tool");
            }
        }
        for (String name : agent.alwaysOffered()) {
            if (!tools.containsKey(name)) {
                throw ToolNames.cannotAlwaysOffer(name);
            }
        }
    }

    /** LangBraid's own tools are always offered. */
    private static boolean isBuiltIn(Tool tool) {
        return tool instanceof ReadResultTool || tool instanceof LoadSkillTool
                || tool instanceof SearchToolsTool;
    }

    private static void checkReserved(List<Tool> own) {
        Map<String, Tool> seen = new LinkedHashMap<>();
        for (Tool tool : own) {
            Tool same = seen.put(tool.spec().name(), tool);
            if (same == null) {
                continue;
            }
            if (same instanceof ReadResultTool || tool instanceof ReadResultTool) {
                throw ToolNames.readResultTaken();
            }
            if (same instanceof LoadSkillTool || tool instanceof LoadSkillTool) {
                throw ToolNames.loadSkillTaken();
            }
            if (same instanceof SearchToolsTool || tool instanceof SearchToolsTool) {
                throw ToolNames.searchToolsTaken();
            }
        }
    }

    /**
     * What the agent's definition tells the model, including the tool that collects typed output
     * if there is one, and without what was added. With a selector, its tools are not among them.
     */
    List<ToolSpec> specs() {
        return specs;
    }

    /**
     * Makes more tools callable. Names that can't be added, or already are, are ignored. Call it
     * only when no tool call of the run is unfinished, or to restore what was added before.
     */
    void offer(Collection<String> names) {
        for (String name : names) {
            Tool tool = addable.get(name);
            if (tool != null && tools.putIfAbsent(name, tool) == null) {
                added.add(tool.spec());
            }
        }
    }

    /** Every tool that the selector can choose, also if it did, or none without a selector. */
    List<ToolSpec> selectable() {
        return selectable == null ? List.of() : List.copyOf(selectable);
    }

    boolean hasSelector() {
        return selectable != null;
    }

    /** The tools that the selector can still choose. */
    List<ToolSpec> available() {
        return selectable().stream().filter(tool -> !tools.containsKey(tool.name())).toList();
    }

    /** Everything that the model has. */
    List<ToolSpec> offered() {
        return Stream.concat(specs.stream(), added.stream()).toList();
    }

    /**
     * Makes the tools callable that were chosen, in the order in which the agent has them, so
     * that it doesn't matter which of several searches ended first.
     */
    void offerChosen(Collection<String> names) {
        offer(selectable().stream().map(ToolSpec::name).filter(names::contains).toList());
    }

    /** Makes the tools of these skills callable. */
    void offerToolsOf(Collection<String> skills) {
        for (String skill : skills) {
            offer(skillOf.entrySet().stream()
                    .filter(entry -> entry.getValue().equals(skill))
                    .map(Map.Entry::getKey).toList());
        }
    }

    /**
     * Makes tools callable again that were added before. One that belongs to a skill is left out
     * if that skill isn't loaded, because the agent can have changed.
     */
    void restore(Collection<String> names, Collection<String> loadedSkills) {
        offer(names.stream()
                .filter(name -> !skillOf.containsKey(name)
                        || loadedSkills.contains(skillOf.get(name)))
                .toList());
    }

    /** The tools that were added and can be called, in the order in which they were added. */
    List<ToolSpec> added() {
        return List.copyOf(added);
    }

    /** The tools that can be called now. */
    List<String> names() {
        return List.copyOf(tools.keySet());
    }

    /** Returns the tool, or null if there is none with that name that can be called now. */
    Tool find(String name) {
        return tools.get(name);
    }

    /**
     * Checks a call's arguments against the tool's input schema.
     *
     * @throws InvalidJsonException if they don't match, or the tool is unknown
     */
    void checkArguments(String toolName, String argumentsJson) {
        Tool tool = find(toolName);
        if (tool == null) {
            throw new InvalidJsonException("there is no tool named " + toolName);
        }
        SchemaValidator.validate(
                Json.parse(tool.spec().inputSchemaJson()), Json.parse(argumentsJson));
    }

    /** Returns the tool's effect, or the most cautious one if the tool is unknown. */
    ToolEffect effectOf(String name) {
        Tool tool = find(name);
        return tool == null ? ToolEffect.SIDE_EFFECT : tool.spec().effect();
    }
}
