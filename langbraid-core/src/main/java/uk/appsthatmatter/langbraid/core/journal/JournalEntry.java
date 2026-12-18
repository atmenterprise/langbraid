// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.time.Instant;

/**
 * One step in a run's journal. Stores must keep every field unchanged.
 *
 * <p>{@code type} and {@code dataJson} are internal to LangBraid. Use a run record to read a run.
 *
 * @param sequence the position in the run's journal, starting at 0
 * @param at when it was written, in whole microseconds so that databases can keep it exactly
 */
public record JournalEntry(
        long sequence, Instant at, int formatVersion, String type, String dataJson) {

    private static final String RUN_FINISHED = "run_finished";

    /** Whether this is the last entry its run will write. */
    public boolean endsRun() {
        return type.equals(RUN_FINISHED);
    }
}
