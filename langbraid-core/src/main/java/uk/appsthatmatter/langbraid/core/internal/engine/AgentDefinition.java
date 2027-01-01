// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.interceptor.ToolInterceptor;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;

/**
 * An agent's complete, checked configuration.
 *
 * @param instructions everything that is sent as instructions, which ends with the catalogue
 * @param contextPolicy null if the application didn't set one
 * @param contentStore where to save large tool results, or null
 * @param compactor summarises a conversation that gets too long, or null to stop the run instead
 * @param skills what the model can load, or null if there are none
 * @param skillCatalogue the part of the instructions that lists the skills, or an empty text
 * @param toolSelector chooses which of the other tools to offer, or null to offer all of them
 * @param alwaysOffered the names of tools that are offered without being chosen
 */
public record AgentDefinition<T>(
        String name,
        ChatModel model,
        String instructions,
        List<Tool> tools,
        List<ToolProvider> toolProviders,
        OutputFormat<T> output,
        int maxOutputRepairs,
        int maxOutputTokens,
        boolean sequentialTools,
        boolean holdText,
        Limits limits,
        Prices prices,
        RetryPolicy retryPolicy,
        Prompts prompts,
        List<ModelInterceptor> modelInterceptors,
        List<ToolInterceptor> toolInterceptors,
        Set<String> approvalRequired,
        ToolGuards toolGuards,
        RunObserver observer,
        RunStore store,
        ContextPolicy contextPolicy,
        ContentStore contentStore,
        Compactor compactor,
        Skills skills,
        String skillCatalogue,
        ToolSelector toolSelector,
        Set<String> alwaysOffered) {

    public AgentDefinition {
        tools = List.copyOf(tools);
        toolProviders = List.copyOf(toolProviders);
        modelInterceptors = List.copyOf(modelInterceptors);
        toolInterceptors = List.copyOf(toolInterceptors);
        approvalRequired = Set.copyOf(approvalRequired);
        alwaysOffered = Set.copyOf(alwaysOffered);
    }

    /** Whether there is a limit to what one model call may send. */
    public boolean hasContextBudget() {
        return ContextBudget.of(this).tokens() != null;
    }

    /** The skills that the model can load, in alphabetical order. */
    List<Skill> skillList() {
        return skills == null ? List.of() : skills.all();
    }

    /** Every tool that is known before a run starts, including those of skills. */
    List<Tool> allTools() {
        if (skills == null) {
            return tools;
        }
        List<Tool> all = new ArrayList<>(tools);
        skillList().forEach(skill -> all.addAll(skill.tools()));
        return all;
    }

    boolean requiresApproval(String toolName) {
        return approvalRequired.contains(toolName);
    }
}
