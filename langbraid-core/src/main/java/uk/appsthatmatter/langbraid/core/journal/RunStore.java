// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.util.List;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Stores the journal of each run. Implementations must be safe to use from many threads. */
public interface RunStore {

    /**
     * Adds entries to the end of a run's journal, all or none.
     *
     * @param expectedSequence how many entries the run must have already
     * @throws ConflictException if it has a different number, because something else wrote to it
     */
    void append(RunId run, long expectedSequence, List<JournalEntry> entries)
            throws ConflictException;

    /** Returns the run's entries in order, or an empty list if the run is unknown. */
    List<JournalEntry> read(RunId run);
}
