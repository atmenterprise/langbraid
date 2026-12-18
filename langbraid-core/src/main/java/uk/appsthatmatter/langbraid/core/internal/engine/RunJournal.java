// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Writes one segment of a run's journal. Nothing can be added once the segment has ended. */
final class RunJournal {

    private final RunStore store;
    private final RunId run;
    private final ReentrantLock lock = new ReentrantLock();
    private long next;
    private boolean wrote;
    private boolean ended;

    /** @param next the sequence number of the next entry, which is 0 for a new run */
    RunJournal(RunStore store, RunId run, long next) {
        this.store = store;
        this.run = run;
        this.next = next;
    }

    /**
     * @throws RunStopped if the segment has ended, so that abandoned work goes no further
     * @throws ConflictException if something else has written to the run
     */
    void append(JournalEvent event) {
        lock.lock();
        try {
            if (ended) {
                throw new RunStopped();
            }
            JournalEntry entry = JournalCodec.encode(next, Instant.now(), event);
            try {
                store.append(run, next, List.of(entry));
            } catch (ConflictException e) {
                // Another process owns the run now, so this one must not write again.
                ended = true;
                throw e;
            }
            next++;
            wrote = true;
            ended = event instanceof JournalEvent.RunFinished
                    || event instanceof JournalEvent.RunPaused;
        } finally {
            lock.unlock();
        }
    }

    /** Whether this segment has written anything, and can still write. */
    boolean canFinish() {
        lock.lock();
        try {
            return wrote && !ended;
        } finally {
            lock.unlock();
        }
    }

    RunStore store() {
        return store;
    }
}
