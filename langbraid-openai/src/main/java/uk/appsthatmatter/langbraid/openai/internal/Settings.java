// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

/**
 * How every request from one model is configured.
 *
 * @param reasoning whether the model reasons, so that its reasoning is requested and kept
 * @param effort the reasoning effort in OpenAI's spelling, or null for the model's default
 * @param temperature null for the model's default
 * @param toolAdditions whether tools added during a conversation are sent, or refused
 */
public record Settings(
        String model,
        boolean reasoning,
        String effort,
        Double temperature,
        boolean toolAdditions) {

    public static final String PROVIDER = "openai";
}
