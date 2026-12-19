// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * Stops a run that goes on too long. Agents called as tools also count towards the limits of the
 * run that called them.
 *
 * <p>Tokens are checked before each model call, so one call can take a run past
 * {@code maxTokens}. An answer that arrives in that call is still returned.
 *
 * <p>Before each model call, the run reserves what the call could cost: its input, estimated
 * from the length of the request, and the most output it may produce. The call is not made if
 * that would take the run past {@code maxCost}. The input estimate can be low, so a run can go
 * slightly past the limit.
 *
 * @param maxDepth how many levels of agents may be called below this one
 * @param maxCost the most the run's model calls may cost, in the currency of the agent's
 *     prices, or null for no limit. Every model the agent can call needs a price.
 */
public record Limits(
        int maxModelCalls, long maxTokens, Duration maxDuration, int maxDepth, BigDecimal maxCost) {

    private static final Limits DEFAULTS =
            new Limits(20, Long.MAX_VALUE, Duration.ofMinutes(10), 3, null);

    public Limits {
        Objects.requireNonNull(maxDuration, "maxDuration");
        if (maxModelCalls < 1 || maxTokens < 1 || !maxDuration.isPositive() || maxDepth < 0
                || (maxCost != null && maxCost.signum() <= 0)) {
            throw new IllegalArgumentException("Limits must be positive");
        }
    }

    /** Limits with no cost limit. */
    public Limits(int maxModelCalls, long maxTokens, Duration maxDuration, int maxDepth) {
        this(maxModelCalls, maxTokens, maxDuration, maxDepth, null);
    }

    /** 20 model calls, 10 minutes, 3 levels of agents and no token or cost limit. */
    public static Limits defaults() {
        return DEFAULTS;
    }

    public static Limits of(int maxModelCalls, Duration maxDuration) {
        return DEFAULTS.withMaxModelCalls(maxModelCalls).withMaxDuration(maxDuration);
    }

    public Limits withMaxModelCalls(int value) {
        return new Limits(value, maxTokens, maxDuration, maxDepth, maxCost);
    }

    public Limits withMaxTokens(long value) {
        return new Limits(maxModelCalls, value, maxDuration, maxDepth, maxCost);
    }

    public Limits withMaxDuration(Duration value) {
        return new Limits(maxModelCalls, maxTokens, value, maxDepth, maxCost);
    }

    public Limits withMaxDepth(int value) {
        return new Limits(maxModelCalls, maxTokens, maxDuration, value, maxCost);
    }

    /** @param value the most the run may cost, or null for no limit */
    public Limits withMaxCost(BigDecimal value) {
        return new Limits(maxModelCalls, maxTokens, maxDuration, maxDepth, value);
    }

    /** For example {@code withMaxCost("2.50")}. */
    public Limits withMaxCost(String value) {
        return withMaxCost(new BigDecimal(value));
    }
}
