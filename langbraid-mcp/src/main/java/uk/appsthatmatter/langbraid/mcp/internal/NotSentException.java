// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

/** A request that failed before it was sent, so that it certainly had no effect. */
final class NotSentException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final boolean worthRepeating;

    /** @param worthRepeating whether the request may succeed on a new connection */
    NotSentException(String message, Throwable cause, boolean worthRepeating) {
        super(message, cause);
        this.worthRepeating = worthRepeating;
    }

    Outcome outcome() {
        return worthRepeating ? Outcome.NOT_SENT : Outcome.NOT_TRIED;
    }
}
