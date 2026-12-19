// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.message;

import java.util.Objects;

/**
 * Content that only one provider understands, such as a reasoning signature. It is stored and
 * returned to that provider unchanged, and left out of requests to any other.
 */
public record ProviderData(String provider, String json) {

    public ProviderData {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(json, "json");
    }
}
