// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.time.Duration;
import java.util.Optional;

/** A failed model call. {@code retryable} means the same request may succeed later. */
public class ModelException extends Exception {

    private static final long serialVersionUID = 1L;

    private final boolean retryable;
    private final Duration retryAfter;

    public ModelException(String message, boolean retryable, Throwable cause) {
        this(message, retryable, null, cause);
    }

    /**
     * @param retryAfter how long the provider asked to wait before trying again, or null if it
     *     didn't say. A negative time counts as no wait.
     */
    public ModelException(
            String message, boolean retryable, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.retryAfter =
                retryAfter != null && retryAfter.isNegative() ? Duration.ZERO : retryAfter;
    }

    public boolean retryable() {
        return retryable;
    }

    /**
     * How long the provider asked to wait before trying again, if it said. An agent waits at
     * least this long before it retries, even if its retry policy would wait less. If its run
     * doesn't have that much time left, the run fails with this exception at once.
     */
    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
