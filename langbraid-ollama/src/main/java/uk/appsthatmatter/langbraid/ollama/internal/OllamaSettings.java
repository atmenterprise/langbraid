// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama.internal;

/**
 * How every request from one model is configured.
 *
 * @param thinking whether to reason first, or null to leave it to the model
 * @param temperature null for the model's default
 * @param seed null for a random seed
 */
public record OllamaSettings(
        String model, int contextSize, Boolean thinking, Double temperature, Integer seed) {}
