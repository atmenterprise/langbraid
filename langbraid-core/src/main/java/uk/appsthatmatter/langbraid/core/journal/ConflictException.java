// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import uk.appsthatmatter.langbraid.core.run.RunId;

/** Something else has written to the same run, or to the same conversation. */
public class ConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ConflictException(RunId run, long expected, long actual) {
        super("Run " + run + " has " + actual + " journal entries, not " + expected);
    }

    protected ConflictException(String message) {
        super(message);
    }
}
