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
     * Input includes tokens read from or written to the cache. When a fallback model answered,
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
            long input = 0;
            long output = 0;
            for (JsonNode attempt : attempts) {
                input += inputTokens(attempt);
                output += attempt.path("output_tokens").asLong();
            }
            return new Usage(input, output);
        }
        long input = usage.inputTokens()
                + usage.cacheReadInputTokens().orElse(0L)
                + usage.cacheCreationInputTokens().orElse(0L);
        return new Usage(input, usage.outputTokens());
    }

    private static long inputTokens(JsonNode attempt) {
        return attempt.path("input_tokens").asLong()
                + attempt.path("cache_read_input_tokens").asLong()
                + attempt.path("cache_creation_input_tokens").asLong();
    }
}
