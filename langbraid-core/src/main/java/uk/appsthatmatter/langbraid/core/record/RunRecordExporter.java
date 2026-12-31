// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import java.util.List;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Exports runs from a store. A run can be exported while it is still in progress. */
public final class RunRecordExporter {

    private final RunStore store;

    public RunRecordExporter(RunStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public RunRecord export(RunId run) {
        return export(run, Redaction.NONE);
    }

    /** @throws IllegalArgumentException if the store doesn't have the run */
    public RunRecord export(RunId run, Redaction redaction) {
        List<JournalEntry> journal = store.read(run);
        // A turn that was given up before it started has only an end.
        if (journal.isEmpty() || journal.getFirst().endsRun()) {
            throw new IllegalArgumentException("Unknown run " + run);
        }
        RunRecordWriter writer = new RunRecordWriter(run, new ValueCapture(redaction));
        journal.forEach(entry -> writer.add(entry.at(), JournalCodec.decode(entry)));
        return writer.finish();
    }
}
