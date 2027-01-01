// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.context.ContextPolicy;

/**
 * An agent's context policy, applied to its model.
 *
 * @param tokens the most input tokens for one call, or null for no limit
 * @param maxResultBytes the largest tool result to send in full, if there is a content store
 * @param previewBytes how much to send of a larger one
 * @param recorded whether the journal says how each call uses the budget. Not for an agent that
 *     uses nothing new, so that its journal stays as it was.
 */
record ContextBudget(Long tokens, int maxResultBytes, int previewBytes, boolean recorded) {

    /** However small the budget, there must be room to say where the rest is. */
    private static final int MIN_RESULT_BYTES = 1024;

    static ContextBudget of(AgentDefinition<?> agent) {
        ContextPolicy policy = agent.contextPolicy() == null
                ? ContextPolicy.defaults()
                : agent.contextPolicy();
        Long tokens = tokens(agent, policy);
        // At about four bytes for each token, this is a quarter of the budget.
        int maxResult = tokens == null
                ? policy.maxResultBytes()
                : (int) Math.max(MIN_RESULT_BYTES, Math.min(policy.maxResultBytes(), tokens));
        boolean recorded = policy.enabled() && (tokens != null
                || agent.contextPolicy() != null || agent.contentStore() != null);
        return new ContextBudget(tokens, maxResult,
                Math.min(policy.previewBytes(), maxResult / 2), recorded);
    }

    private static Long tokens(AgentDefinition<?> agent, ContextPolicy policy) {
        if (!policy.enabled()) {
            return null;
        }
        if (policy.maxInputTokens() != null) {
            return policy.maxInputTokens();
        }
        Long window = agent.model().info().contextWindow();
        if (window == null) {
            return null;
        }
        // An answer can't take more than is left, whatever the agent allows it.
        long answer = agent.maxOutputTokens() <= window / 2
                ? agent.maxOutputTokens()
                : window / 4;
        return Math.max(1, window - answer - window / 10);
    }
}
