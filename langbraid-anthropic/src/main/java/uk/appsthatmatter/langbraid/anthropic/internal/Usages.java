// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.fasterxml.jackson.databind.JsonNode;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Counts the tokens a response used. */
final class Usages {

    private Usages() {}

    /**
     * Claude reports cached tokens apart from the rest of the input, and LangBraid's input includes
     * them. When a fallback model answered,
     * the top-level usage covers only its attempt, so every attempt in {@code iterations} is
     * added up instead.
     *
     * @param iterations the usage of each attempt, or null
     */
    static Usage of(com.anthropic.models.messages.Usage usage, JsonValue iterations) {
        JsonNode attempts = iterations == null
                ? null
                : ObjectMappers.jsonMapper().valueToTree(iterations);
        if (attempts != null && attempts.isArray() && !attempts.isEmpty()) {
            Usage total = Usage.NONE;
            for (JsonNode attempt : attempts) {
                total = total.plus(usage(
                        attempt.path("input_tokens").asLong(),
                        attempt.path("output_tokens").asLong(),
                        attempt.path("cache_read_input_tokens").asLong(),
                        attempt.path("cache_creation_input_tokens").asLong()));
            }
            return total;
        }
        return usage(usage.inputTokens(), usage.outputTokens(),
                usage.cacheReadInputTokens().orElse(0L),
                usage.cacheCreationInputTokens().orElse(0L));
    }

    private static Usage usage(long uncached, long output, long cacheRead, long cacheWrite) {
        return new Usage(uncached + cacheRead + cacheWrite, output, cacheRead, cacheWrite);
    }
}
