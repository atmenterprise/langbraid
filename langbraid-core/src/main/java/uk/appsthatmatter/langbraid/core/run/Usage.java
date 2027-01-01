// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/**
 * Tokens used.
 *
 * @param inputTokens every input token, including those read from or written to a cache
 * @param cacheReadInputTokens the input tokens read from a cache, or 0 if none were reported
 * @param cacheWriteInputTokens the input tokens written to a cache, or 0 if none were reported
 */
public record Usage(
        long inputTokens,
        long outputTokens,
        long cacheReadInputTokens,
        long cacheWriteInputTokens) {

    public static final Usage NONE = new Usage(0, 0);

    /** Usage without cached tokens. */
    public Usage(long inputTokens, long outputTokens) {
        this(inputTokens, outputTokens, 0, 0);
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }

    /** Both usages together. */
    public Usage plus(Usage other) {
        return new Usage(
                inputTokens + other.inputTokens,
                outputTokens + other.outputTokens,
                cacheReadInputTokens + other.cacheReadInputTokens,
                cacheWriteInputTokens + other.cacheWriteInputTokens);
    }
}
