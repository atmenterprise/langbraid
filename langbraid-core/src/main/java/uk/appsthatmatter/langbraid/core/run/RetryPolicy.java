// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import java.time.Duration;
import java.util.Objects;

/** Repeats model calls that fail temporarily, waiting twice as long each time. */
public record RetryPolicy(int maxAttempts, Duration firstDelay) {

    private static final int MAX_DOUBLINGS = 6;

    public RetryPolicy {
        Objects.requireNonNull(firstDelay, "firstDelay");
        if (maxAttempts < 1 || firstDelay.isNegative()) {
            throw new IllegalArgumentException("Need at least one attempt and no negative delay");
        }
    }

    /** Three attempts, waiting one second and then two. */
    public static RetryPolicy defaults() {
        return new RetryPolicy(3, Duration.ofSeconds(1));
    }

    public static RetryPolicy none() {
        return new RetryPolicy(1, Duration.ZERO);
    }

    /** The wait after the given failed attempt, where the first is 1. */
    public Duration delayAfter(int attempt) {
        return firstDelay.multipliedBy(1L << Math.min(attempt - 1, MAX_DOUBLINGS));
    }
}
