// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

/**
 * How every request from one model is configured.
 *
 * @param thoughts whether summaries of the model's thinking are returned
 * @param thinkingLevel the name of a {@code ThinkingLevel}, or null for the model's default
 * @param temperature null for the model's default
 */
public record Settings(String model, boolean thoughts, String thinkingLevel, Double temperature) {

    public static final String PROVIDER = "gemini";
}
