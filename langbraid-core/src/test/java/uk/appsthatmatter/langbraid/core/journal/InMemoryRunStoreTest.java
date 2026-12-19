// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.run.RunId;

class InMemoryRunStoreTest {

    private static final RunId RUN = new RunId("run");

    @Test
    void keepsEntriesInOrder() {
        RunStore store = new InMemoryRunStore();
        store.append(RUN, 0, List.of(entry(0, "a"), entry(1, "b")));
        store.append(RUN, 2, List.of(entry(2, "c")));
        assertEquals(List.of("a", "b", "c"),
                store.read(RUN).stream().map(JournalEntry::type).toList());
    }

    @Test
    void rejectsASecondWriter() {
        RunStore store = new InMemoryRunStore();
        store.append(RUN, 0, List.of(entry(0, "a")));
        assertThrows(ConflictException.class,
                () -> store.append(RUN, 0, List.of(entry(0, "b"))));
        assertEquals(1, store.read(RUN).size());
    }

    @Test
    void forgetsOldFinishedRunsButNeverUnfinishedOnes() {
        RunStore store = new InMemoryRunStore(2);
        store.append(new RunId("unfinished"), 0, List.of(entry(0, "a")));
        store.append(new RunId("finished"), 0, List.of(entry(0, "run_finished")));
        store.append(new RunId("new"), 0, List.of(entry(0, "a")));
        assertEquals(1, store.read(new RunId("unfinished")).size());
        assertEquals(0, store.read(new RunId("finished")).size());
        assertEquals(1, store.read(new RunId("new")).size());
    }

    private static JournalEntry entry(long sequence, String type) {
        return new JournalEntry(sequence, Instant.EPOCH, 1, type, "{}");
    }
}
