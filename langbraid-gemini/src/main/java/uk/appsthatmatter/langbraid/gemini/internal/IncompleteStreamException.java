// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

/** The connection ended before the response was complete. */
final class IncompleteStreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    IncompleteStreamException() {
        super("Gemini's response ended early");
    }
}
