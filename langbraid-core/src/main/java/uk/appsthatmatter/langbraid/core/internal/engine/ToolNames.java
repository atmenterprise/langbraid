// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Checks tool names when an agent is built, and again when a run adds tools. */
public final class ToolNames {

    /** Accepted by all supported providers. */
    private static final Pattern VALID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

    private ToolNames() {}

    /** An application's tool has the name of the one that reads saved results. */
    public static IllegalArgumentException readResultTaken() {
        return new IllegalArgumentException("An agent with a content store has its own tool named "
                + ContextPolicy.READ_RESULT + ", so another tool can't have that name");
    }

    /** An application's tool has the name of the one that loads skills. */
    public static IllegalArgumentException loadSkillTaken() {
        return new IllegalArgumentException("An agent with skills has its own tool named "
                + Skills.LOAD_SKILL + ", so another tool can't have that name");
    }

    /** An application's tool has the name of the one that searches tools. */
    public static IllegalArgumentException searchToolsTaken() {
        return new IllegalArgumentException("An agent with a tool search has its own tool named "
                + ToolSelector.SEARCH_TOOLS + ", so another tool can't have that name");
    }

    /** A tool that should always be offered doesn't exist, or belongs to a skill. */
    public static IllegalArgumentException cannotAlwaysOffer(String name) {
        return new IllegalArgumentException("Tool " + name + " can't always be offered, because"
                + " it is not one of the agent's own tools");
    }

    /** @throws IllegalArgumentException if a name is unusable or appears twice */
    public static void check(List<ToolSpec> tools) {
        Set<String> seen = new HashSet<>();
        for (ToolSpec tool : tools) {
            if (!VALID.matcher(tool.name()).matches()) {
                throw new IllegalArgumentException("Invalid tool name '" + tool.name()
                        + "'. Use up to 64 letters, digits, underscores or hyphens.");
            }
            if (!seen.add(tool.name())) {
                throw new IllegalArgumentException("Two tools are named " + tool.name());
            }
        }
    }
}
