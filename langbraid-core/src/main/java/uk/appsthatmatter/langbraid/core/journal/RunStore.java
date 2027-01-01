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
     * @param entries numbered on from {@code expectedSequence}
     * @throws ConflictException if it has a different number, because something else wrote to it
     */
    void append(RunId run, long expectedSequence, List<JournalEntry> entries)
            throws ConflictException;

    /** Returns the run's entries in order, or an empty list if the run is unknown. */
    List<JournalEntry> read(RunId run);

    /**
     * Whether the run has any entries.
     *
     * <p>The default reads the whole journal, so a store should override it.
     */
    default boolean exists(RunId run) {
        return !read(run).isEmpty();
    }

    /**
     * Returns the entries from the last one of a type to the end of the run's journal, in order.
     * They keep their sequence numbers, so the journal's size is the last one's number plus one.
     *
     * <p>Returns an empty list if the run has no entry of that type, or is unknown. It never
     * falls back to the whole journal: a caller that needs it then calls {@link #read}.
     *
     * <p>The default reads the whole journal, so a store should override it.
     *
     * @param type the {@link JournalEntry#type} to look for
     */
    default List<JournalEntry> readFromLast(RunId run, String type) {
        List<JournalEntry> journal = read(run);
        for (int i = journal.size() - 1; i >= 0; i--) {
            if (journal.get(i).type().equals(type)) {
                return List.copyOf(journal.subList(i, journal.size()));
            }
        }
        return List.of();
    }

    /**
     * Deletes a run's whole journal. Does nothing if the run is unknown. The runs that it started
     * have their own journals, which are kept.
     *
     * <p>A run must not be deleted while it is running or being resumed: the process that runs it
     * could still add entries, and the rest of its journal would be missing. A run that another
     * run started must be kept until that run has finished too, even if it has finished itself:
     * without its journal, resuming the other run would start it again and repeat its effects.
     *
     * <p>The run of a conversation's turn must only be deleted with the rest of the conversation:
     * later turns need it, and fail without it. {@code Conversations.delete} does that.
     *
     * <p>Only this journal is deleted. Whatever else refers to the run, such as the entries that
     * {@code langbraid-server} keeps for the runs it starts, then sees a run that never started,
     * and may start it again.
     *
     * @throws UnsupportedOperationException if the store can't delete runs, which is the default
     */
    default void delete(RunId run) {
        throw new UnsupportedOperationException(
                getClass().getName() + " does not support deleting runs");
    }
}
