// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** Tokens used. {@code inputTokens} includes tokens read from or written to a cache. */
public record Usage(long inputTokens, long outputTokens) {

    public static final Usage NONE = new Usage(0, 0);

    public long totalTokens() {
        return inputTokens + outputTokens;
    }
}
