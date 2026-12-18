// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import java.time.Duration;
import java.util.Objects;

/**
 * Stops a run that goes on too long. Agents called as tools also count towards the limits of the
 * run that called them.
 *
 * <p>Tokens are checked before each model call, so one call can take a run past
 * {@code maxTokens}. An answer that arrives in that call is still returned.
 *
 * @param maxDepth how many levels of agents may be called below this one
 */
public record Limits(int maxModelCalls, long maxTokens, Duration maxDuration, int maxDepth) {

    private static final Limits DEFAULTS =
            new Limits(20, Long.MAX_VALUE, Duration.ofMinutes(10), 3);

    public Limits {
        Objects.requireNonNull(maxDuration, "maxDuration");
        if (maxModelCalls < 1 || maxTokens < 1 || !maxDuration.isPositive() || maxDepth < 0) {
            throw new IllegalArgumentException("Limits must be positive");
        }
    }

    /** 20 model calls, 10 minutes, 3 levels of agents and no token limit. */
    public static Limits defaults() {
        return DEFAULTS;
    }

    public static Limits of(int maxModelCalls, Duration maxDuration) {
        return DEFAULTS.withMaxModelCalls(maxModelCalls).withMaxDuration(maxDuration);
    }

    public Limits withMaxModelCalls(int value) {
        return new Limits(value, maxTokens, maxDuration, maxDepth);
    }

    public Limits withMaxTokens(long value) {
        return new Limits(maxModelCalls, value, maxDuration, maxDepth);
    }

    public Limits withMaxDuration(Duration value) {
        return new Limits(maxModelCalls, maxTokens, value, maxDepth);
    }

    public Limits withMaxDepth(int value) {
        return new Limits(maxModelCalls, maxTokens, maxDuration, value);
    }
}
