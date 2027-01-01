// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Gives the model a skill's instructions, or the text of one of its resources. Both come from
 * what the skills hold in memory, never from a file.
 */
public record LoadSkillTool(ToolSpec spec, Skills skills, Prompts prompts) implements Tool {

    private static final String NAME = "name";
    private static final String RESOURCE = "resource";

    public static LoadSkillTool of(Skills skills, Prompts prompts) {
        return new LoadSkillTool(new ToolSpec(Skills.LOAD_SKILL, prompts.loadSkillDescription(),
                Json.write(inputSchema()), ToolEffect.READ_ONLY), skills, prompts);
    }

    private static ObjectNode inputSchema() {
        ObjectNode schema = Json.object().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject(NAME).put("type", "string");
        properties.putObject(RESOURCE).put("type", "string");
        schema.putArray("required").add(NAME);
        return schema.put("additionalProperties", false);
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("Skills can only be loaded by an agent");
        }
        JsonNode arguments = Json.parse(argumentsJson);
        String name = arguments.path(NAME).asText();
        Optional<Skill> found = skills.find(name);
        if (found.isEmpty()) {
            return ToolOutput.error(prompts.unknownSkill(
                    name, skills.all().stream().map(Skill::name).toList()));
        }
        Skill skill = found.get();
        String resource = resource(arguments);
        if (resource.isEmpty()) {
            caller.run().skills().read(caller.callId(), skill);
            return ToolOutput.of(prompts.skillLoaded(name, skill.instructions(),
                    skill.resources(), toolNames(skill)));
        }
        try {
            return ToolOutput.of(skill.readResource(resource));
        } catch (IllegalArgumentException e) {
            return ToolOutput.error(
                    prompts.unknownResource(name, e.getMessage(), skill.resources()));
        }
    }

    /** Some models give an empty path instead of leaving it out. */
    private static String resource(JsonNode arguments) {
        return arguments.path(RESOURCE).asText().strip();
    }

    private static List<String> toolNames(Skill skill) {
        return skill.tools().stream().map(tool -> tool.spec().name()).toList();
    }

    /** The skill whose instructions a call asks for, or null if it asks for something else. */
    static String skillAskedFor(Part.ToolCall call) {
        if (!call.name().equals(Skills.LOAD_SKILL)) {
            return null;
        }
        try {
            JsonNode arguments = Json.parse(call.argumentsJson());
            return resource(arguments).isEmpty() ? arguments.path(NAME).asText() : null;
        } catch (InvalidJsonException e) {
            return null;
        }
    }
}
