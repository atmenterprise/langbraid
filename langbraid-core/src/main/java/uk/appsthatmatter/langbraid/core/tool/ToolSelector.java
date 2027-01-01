// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.Collection;

/**
 * Chooses which of an agent's tools the model is offered, so that an agent can have many tools
 * without describing all of them in every call.
 *
 * <pre>{@code
 * Agent.builder("support").model(model)
 *         .tools(mcp.tools("tickets"))
 *         .toolSelector(ToolSelector.search())
 *         .build();
 * }</pre>
 *
 * <p>With {@link #search()} the model looks for the tools it needs. Implement this interface to
 * choose for it instead, for example by what the user asks or may do.
 *
 * <p>A tool that isn't offered can't be called. One that is offered keeps its effect, its approval
 * rule and its policy, and stays offered until the run or conversation ends: a selector only ever
 * adds tools. So a selector saves context, and isn't a way to take a permission back.
 */
@FunctionalInterface
public interface ToolSelector {

    /** The name of the tool that the model searches with. */
    String SEARCH_TOOLS = "search_tools";

    /**
     * Chooses tools to add to those that the model has. Called on the run's thread before each
     * model call, unless every tool is offered already. What it returns is saved before the call,
     * so a run that resumes doesn't ask again. It is asked again if the run resumes with a
     * changed agent.
     *
     * @return the names of tools in {@link ToolSelection#available}, or none to add nothing. Those
     *     of tools that are offered already are ignored.
     * @throws Exception if it can't choose, which fails the run, as does returning null or the
     *     name of a tool that the agent doesn't have. To go on without more tools instead, catch
     *     the problem and return none.
     */
    Collection<String> select(ToolSelection selection) throws Exception;

    /** Lets the model find up to three tools or skills with each search. See {@link #search(int)}. */
    static ToolSelector search() {
        return search(3);
    }

    /**
     * Lets the model search for tools with the tool {@value #SEARCH_TOOLS}. What it finds is
     * offered from the next model call on. The search compares words with the names and
     * descriptions of the tools, and needs no model or index.
     *
     * <p>Skills are found in the same way. The model is then told only their names at first, and
     * the search says what they are for.
     *
     * @param maxResults how many tools and skills one search finds at most. Each tool that is
     *     found takes room in every later call, so a high number can undo what was saved.
     */
    static ToolSelector search(int maxResults) {
        return new ToolSearch(maxResults);
    }
}
