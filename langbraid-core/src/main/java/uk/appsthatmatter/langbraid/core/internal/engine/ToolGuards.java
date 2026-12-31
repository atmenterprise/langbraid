// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.HashMap;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;

/** The policies of an agent's tools, with their state, which all runs of the agent share. */
public final class ToolGuards {

    private static final ToolGuard UNGUARDED =
            new ToolGuard(ToolPolicy.none(), System::nanoTime);

    private final Map<String, ToolGuard> guards = new HashMap<>();

    public ToolGuards(Map<String, ToolPolicy> policies) {
        policies.forEach((name, policy) ->
                guards.put(name, new ToolGuard(policy, System::nanoTime)));
    }

    ToolGuard of(String toolName) {
        return guards.getOrDefault(toolName, UNGUARDED);
    }

    /**
     * Checks that each policy fits its tool.
     *
     * @param tools the tools by name
     * @param complete whether these are all the tools, so that each policy must have one
     * @throws IllegalArgumentException if a policy can't be applied
     */
    public void check(Map<String, Tool> tools, boolean complete) {
        guards.forEach((name, guard) -> {
            Tool tool = tools.get(name);
            if (tool != null) {
                check(name, tool, guard.policy());
            } else if (complete) {
                throw new IllegalArgumentException(
                        "There is a policy for " + name + ", but there is no such tool");
            }
        });
    }

    private static void check(String name, Tool tool, ToolPolicy policy) {
        ToolEffect effect = tool.spec().effect();
        if (policy.cache() != null && effect != ToolEffect.READ_ONLY) {
            throw new IllegalArgumentException("Tool " + name + " is " + effect
                    + ", so its results can't be cached. Only READ_ONLY tools can have a cache.");
        }
        if (!(tool instanceof NestedRunTool)) {
            return;
        }
        if (policy.timeout() != null) {
            // Its run is journalled and can pause for a person, so it must end by its own rules.
            throw new IllegalArgumentException("Tool " + name + " is an agent or graph, which"
                    + " can't have a tool timeout. Set maxDuration in its limits instead.");
        }
        if (policy.cache() != null) {
            // A cached answer would skip the approvals inside its run.
            throw new IllegalArgumentException("Tool " + name
                    + " is an agent or graph, so its results can't be cached");
        }
    }
}
