// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.content;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.run.RunId;

class InMemoryContentStoreTest {

    private static final RunId RUN = RunId.random();

    @Test
    void forgetsWhatWasUsedLongestAgo() {
        ContentStore store = new InMemoryContentStore(3 * 1256);
        ContentRef first = store.save(RUN, "1".repeat(1000));
        ContentRef second = store.save(RunId.random(), "2".repeat(1000));
        ContentRef third = store.save(RUN, "3".repeat(1000));
        store.read(RUN, first);
        store.save(RUN, "4".repeat(1000));
        assertEquals("1".repeat(1000), store.read(RUN, first));
        assertEquals("3".repeat(1000), store.read(RUN, third));
        assertThrows(MissingContentException.class, () -> store.read(RUN, second));
    }

    @Test
    void countsWhatWasDeletedOrReplacedOnce() {
        ContentStore store = new InMemoryContentStore(2 * 1256);
        for (int i = 0; i < 5; i++) {
            store.save(RUN, "1".repeat(1000));
        }
        store.delete(RUN);
        ContentRef first = store.save(RUN, "2".repeat(1000));
        store.save(RUN, "3".repeat(1000));
        store.save(RUN, "3".repeat(1000));
        assertEquals("2".repeat(1000), store.read(RUN, first));
    }

    @Test
    void limitsTheNumberOfSmallContents() {
        ContentStore store = new InMemoryContentStore(10_000);
        ContentRef first = store.save(RUN, "first");
        for (int i = 0; i < 100; i++) {
            store.save(RUN, "" + i);
        }
        assertThrows(MissingContentException.class, () -> store.read(RUN, first));
    }

    @Test
    void refusesWhatCanNeverFitAndKeepsTheRest() {
        ContentStore store = new InMemoryContentStore(1000);
        ContentRef small = store.save(RUN, "small");
        assertThrows(ContentStoreException.class, () -> store.save(RUN, "x".repeat(1001)));
        assertEquals("small", store.read(RUN, small));
    }
}
