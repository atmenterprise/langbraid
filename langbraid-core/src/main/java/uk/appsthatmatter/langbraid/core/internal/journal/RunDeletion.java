// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import java.time.Instant;
import java.util.ArrayList;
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

    private static final String TOOL_FINISHED = "tool_finished";

    /**
     * A run in the store.
     *
     * @param lastEntry when its last entry was written
     * @param savedContent whether its journal refers to content in a content store
     */
    public record Stored(RunId run, boolean ended, Instant lastEntry, boolean savedContent) {}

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
        for (Stored each : tree(store, run, journal)) {
            beforeRun.accept(each.run());
            store.delete(each.run());
        }
    }

    /**
     * Lists a run and every run below it that the store still has, the deepest first. It always
     * reads whole journals: a child can be listed before the last checkpoint.
     *
     * @throws IllegalArgumentException if an entry can't be read
     */
    public static List<Stored> tree(RunStore store, RunId run, List<JournalEntry> journal) {
        List<Stored> runs = new ArrayList<>();
        addTree(store, run, journal, runs);
        return runs;
    }

    private static void addTree(
            RunStore store, RunId run, List<JournalEntry> journal, List<Stored> runs) {
        boolean savedContent = false;
        for (JournalEntry entry : journal) {
            if (entry.type().equals(AGENT_CALLED)
                    && JournalCodec.decode(entry) instanceof JournalEvent.AgentCalled called) {
                RunId child = new RunId(called.childRunId());
                List<JournalEntry> childJournal = store.read(child);
                // Without a journal, it never started or was deleted by an earlier attempt.
                if (!childJournal.isEmpty()) {
                    addTree(store, child, childJournal, runs);
                }
            }
            savedContent |= savedContent(entry);
        }
        runs.add(new Stored(run, journal.getLast().endsRun(), journal.getLast().at(), savedContent));
    }

    /** Looks for the field's name first, because few results are saved and decoding takes time. */
    private static boolean savedContent(JournalEntry entry) {
        return entry.type().equals(TOOL_FINISHED) && entry.dataJson().contains("\"content\":{")
                && JournalCodec.decode(entry) instanceof JournalEvent.ToolFinished finished
                && finished.content() != null;
    }
}
