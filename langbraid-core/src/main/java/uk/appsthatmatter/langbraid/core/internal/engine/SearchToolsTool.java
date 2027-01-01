// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSearch;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Lets the model find tools that it isn't offered yet, and skills. The result only names the
 * tools: what they do comes with them in the next call, and is often written by an MCP server.
 *
 * @param skills the agent's skills, or null
 */
public record SearchToolsTool(ToolSpec spec, ToolSearch search, Skills skills, Prompts prompts)
        implements Tool {

    private static final String QUERY = "query";

    public static SearchToolsTool of(ToolSearch search, Skills skills, Prompts prompts) {
        return new SearchToolsTool(new ToolSpec(ToolSelector.SEARCH_TOOLS,
                prompts.searchToolsDescription(), Json.write(inputSchema()),
                ToolEffect.READ_ONLY), search, skills, prompts);
    }

    private static ObjectNode inputSchema() {
        ObjectNode schema = Json.object().put("type", "object");
        schema.putObject("properties").putObject(QUERY).put("type", "string");
        schema.putArray("required").add(QUERY);
        return schema.put("additionalProperties", false);
    }

    @Override
    public ToolOutput call(String argumentsJson, ToolContext context) {
        if (!(context instanceof CallScope caller)) {
            throw new IllegalArgumentException("Tools can only be searched by an agent");
        }
        ChosenTools chosen = caller.run().chosenTools();
        List<SearchIndex.Entry> entries = new ArrayList<>();
        // Tools first, as the model already knows the names of the skills.
        chosen.selectable().forEach(tool -> entries.add(
                new SearchIndex.Entry(tool.name(), tool.description(), false)));
        if (skills != null) {
            skills.all().forEach(skill -> entries.add(
                    new SearchIndex.Entry(skill.name(), skill.description(), true)));
        }
        List<String> tools = new ArrayList<>();
        Map<String, String> found = new LinkedHashMap<>();
        String query = Json.parse(argumentsJson).path(QUERY).asText();
        for (SearchIndex.Entry entry : SearchIndex.find(query, entries, search.maxResults())) {
            if (entry.isSkill()) {
                found.put(entry.name(), entry.description());
            } else {
                tools.add(entry.name());
            }
        }
        chosen.found(caller.callId(), tools);
        return ToolOutput.of(tools.isEmpty() && found.isEmpty()
                ? prompts.nothingFound()
                : prompts.toolsFound(tools, Collections.unmodifiableMap(found)));
    }
}
