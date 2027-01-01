// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.Set;

/**
 * Identifies a model, for example {@code anthropic} and {@code claude-opus-5-5}, and says what it
 * can do.
 *
 * @param contextWindow the most tokens a call can hold, input and output together, or null if
 *     that is not known
 */
public record ModelInfo(
        String provider, String model, Set<Capability> capabilities, Long contextWindow) {

    /** An optional feature that an agent may depend on. */
    public enum Capability {
        TOOLS,
        STRUCTURED_OUTPUT,
        /** Accepts tools added during a conversation, in {@link ChatRequest#toolAdditions()}. */
        TOOL_ADDITIONS
    }

    public ModelInfo {
        capabilities = Set.copyOf(capabilities);
        if (contextWindow != null && contextWindow < 1) {
            throw new IllegalArgumentException("The context window must be positive");
        }
    }

    /** A model whose context window is not known. */
    public ModelInfo(String provider, String model, Set<Capability> capabilities) {
        this(provider, model, capabilities, null);
    }

    /** The same model with this context window, in tokens. */
    public ModelInfo withContextWindow(long tokens) {
        return new ModelInfo(provider, model, capabilities, tokens);
    }

    public boolean supports(Capability capability) {
        return capabilities.contains(capability);
    }
}
