// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import java.util.List;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Deletes a run together with the runs that its calls started. They are only listed in its
 * journal, so they are deleted before it, and a deletion that stops halfway can be repeated.
 */
public final class RunDeletion {

    private static final String AGENT_CALLED = "agent_called";

    private RunDeletion() {}

    /**
     * Finds out whether the store can delete, by deleting a run that it doesn't have.
     *
     * @throws UnsupportedOperationException if it can't
     */
    public static void checkSupported(RunStore store) {
        store.delete(RunId.random());
    }

    /**
     * Deletes a run and every run below it, the deepest first.
     *
     * @param journal the run's journal, which has ended. The runs below it need not have: nothing
     *     resumes them once the run has ended.
     * @param beforeRun is given each run just before it is deleted
     * @throws IllegalStateException if the run has not ended. Resuming it would otherwise start
     *     the runs below it again, and repeat their effects.
     */
    public static void delete(
            RunStore store, RunId run, List<JournalEntry> journal, Consumer<RunId> beforeRun) {
        if (journal.isEmpty() || !journal.getLast().endsRun()) {
            throw new IllegalStateException("Run " + run + " has not finished");
        }
        deleteTree(store, run, journal, beforeRun);
    }

    private static void deleteTree(
            RunStore store, RunId run, List<JournalEntry> journal, Consumer<RunId> beforeRun) {
        for (JournalEntry entry : journal) {
            if (entry.type().equals(AGENT_CALLED)
                    && JournalCodec.decode(entry) instanceof JournalEvent.AgentCalled called) {
                RunId child = new RunId(called.childRunId());
                List<JournalEntry> childJournal = store.read(child);
                // Without a journal, it never started or was deleted by an earlier attempt.
                if (!childJournal.isEmpty()) {
                    deleteTree(store, child, childJournal, beforeRun);
                }
            }
        }
        beforeRun.accept(run);
        store.delete(run);
    }
}
