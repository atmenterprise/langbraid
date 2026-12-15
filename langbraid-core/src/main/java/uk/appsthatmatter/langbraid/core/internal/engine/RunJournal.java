package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Writes one run's journal. Nothing can be added once the run has finished. */
final class RunJournal {

    private final RunStore store;
    private final RunId run;
    private final ReentrantLock lock = new ReentrantLock();
    private long next;
    private boolean finished;

    RunJournal(RunStore store, RunId run) {
        this.store = store;
        this.run = run;
    }

    /** @throws RunStopped if the run has finished, so that abandoned work goes no further */
    void append(JournalEvent event) {
        lock.lock();
        try {
            if (finished) {
                throw new RunStopped();
            }
            JournalEntry entry = JournalCodec.encode(next, Instant.now(), event);
            store.append(run, next, List.of(entry));
            next++;
            finished = entry.endsRun();
        } finally {
            lock.unlock();
        }
    }

    boolean isStarted() {
        lock.lock();
        try {
            return next > 0;
        } finally {
            lock.unlock();
        }
    }

    RunStore store() {
        return store;
    }
}
