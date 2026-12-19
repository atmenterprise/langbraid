// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.Set;

/**
 * Identifies a model, for example {@code anthropic} and {@code claude-opus-5-5}, and says what it
 * can do.
 */
public record ModelInfo(String provider, String model, Set<Capability> capabilities) {

    /** An optional feature that an agent may depend on. */
    public enum Capability { TOOLS, STRUCTURED_OUTPUT }

    public ModelInfo {
        capabilities = Set.copyOf(capabilities);
    }

    public boolean supports(Capability capability) {
        return capabilities.contains(capability);
    }
}
