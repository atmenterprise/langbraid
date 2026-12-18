// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import java.util.Set;

/**
 * How every request from one model is configured.
 *
 * @param effort the name of an {@code OutputConfig.Effort}
 */
public record RequestSettings(
        String model,
        String effort,
        boolean summarizeReasoning,
        boolean promptCaching,
        boolean refusalFallback) {

    public static final String PROVIDER = "anthropic";

    /** Models whose requests accept {@code fallbacks: "default"}. */
    private static final Set<String> WITH_FALLBACK = Set.of(
            "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5",
            "claude-sonnet-5-5");

    public static boolean hasFallback(String model) {
        return WITH_FALLBACK.contains(model);
    }
}
