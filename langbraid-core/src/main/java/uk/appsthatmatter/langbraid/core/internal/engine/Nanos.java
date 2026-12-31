// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Durations as nanoseconds, for comparing with {@link System#nanoTime}. */
final class Nanos {

    private Nanos() {}

    /** At most about 292 years, which is what a {@code long} can hold. */
    static long of(Duration duration) {
        return TimeUnit.NANOSECONDS.convert(duration);
    }
}
