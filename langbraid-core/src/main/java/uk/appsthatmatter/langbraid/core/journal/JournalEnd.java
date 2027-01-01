// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.time.Instant;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Where a journal ends, as {@link RunStore#listByLastEntry} finds it.
 *
 * @param at when its last entry was written
 */
public record JournalEnd(RunId run, Instant at) {

    public JournalEnd {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(at, "at");
    }
}
