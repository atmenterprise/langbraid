// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import java.util.List;
import java.util.Set;

/**
 * How every request from one model is configured.
 *
 * @param effort the name of an {@code OutputConfig.Effort}
 * @param toolAdditions whether tools added during a conversation are sent, or refused
 * @param clientBetas the beta features that the client itself asks for. A request that has its
 *     own beta header replaces them.
 */
public record RequestSettings(
        String model,
        String effort,
        boolean summarizeReasoning,
        boolean promptCaching,
        boolean refusalFallback,
        boolean toolAdditions,
        List<String> clientBetas) {

    public static final String PROVIDER = "anthropic";

    /** Models whose requests accept {@code fallbacks: "default"}. */
    private static final Set<String> WITH_FALLBACK = Set.of(
            "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5",
            "claude-sonnet-5-5");

    /**
     * Models that Anthropic may pass to Claude Sonnet 5, which doesn't accept the system messages
     * that add tools.
     */
    private static final Set<String> FALLBACK_WITHOUT_TOOL_ADDITIONS =
            Set.of("claude-sonnet-5-5");

    public static boolean hasFallback(String model) {
        return WITH_FALLBACK.contains(model);
    }

    /** Whether to ask for a fallback, for a request that does or doesn't add tools. */
    boolean asksForFallback(boolean addsTools) {
        return refusalFallback
                && !(addsTools && FALLBACK_WITHOUT_TOOL_ADDITIONS.contains(model));
    }
}
