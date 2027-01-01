// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import java.util.List;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** A store that an application wrote for 0.1.1, which has only the two methods there were. */
class StoreFromV011Test extends RunStoreContract {

    private final InMemoryRunStore inner = new InMemoryRunStore();

    @Override
    protected RunStore store() {
        return new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                inner.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return inner.read(run);
            }
        };
    }
}
