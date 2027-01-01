// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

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
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolProvider;

/**
 * An agent's complete, checked configuration.
 *
 * @param contextPolicy null if the application didn't set one
 * @param contentStore where to save large tool results, or null
 * @param compactor summarises a conversation that gets too long, or null to stop the run instead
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
        Compactor compactor) {

    public AgentDefinition {
        tools = List.copyOf(tools);
        toolProviders = List.copyOf(toolProviders);
        modelInterceptors = List.copyOf(modelInterceptors);
        toolInterceptors = List.copyOf(toolInterceptors);
        approvalRequired = Set.copyOf(approvalRequired);
    }

    /** Whether there is a limit to what one model call may send. */
    public boolean hasContextBudget() {
        return ContextBudget.of(this).tokens() != null;
    }

    boolean requiresApproval(String toolName) {
        return approvalRequired.contains(toolName);
    }
}
