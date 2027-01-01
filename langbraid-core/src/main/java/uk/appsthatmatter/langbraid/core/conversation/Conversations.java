// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.internal.journal.ConversationLog;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.journal.RunDeletion;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Reads and deletes the conversations in a store. {@code Retention} deletes their stored content
 * too, and can find those that are old.
 *
 * <pre>{@code
 * Conversation conversation = new Conversations(store).read(id).orElseThrow();
 * RunId latest = conversation.turns().getLast().run();
 * }</pre>
 */
public final class Conversations {

    private final RunStore store;

    public Conversations(RunStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * Returns the conversation, or nothing if it has no turns. This doesn't check who asks: use
     * {@link Conversation#belongsTo} before showing it to anyone.
     */
    public Optional<Conversation> read(ConversationId id) {
        Objects.requireNonNull(id, "id");
        List<ConversationLog.Turn> logged = ConversationLog.turns(store, id);
        if (logged.isEmpty()) {
            return Optional.empty();
        }
        List<ConversationTurn> turns = new ArrayList<>();
        for (ConversationLog.Turn turn : logged) {
            // The log can lack the start of a run whose process ended just after saving it.
            boolean started = turn.started()
                    || ConversationLog.isTurnOf(id, store.read(turn.run()));
            turns.add(new ConversationTurn(turn.run(), turn.agentName(), turn.at(), started));
        }
        ConversationLog.Turn first = logged.getFirst();
        return Optional.of(new Conversation(id, first.user(), first.tenant(), turns));
    }

    /**
     * Deletes a conversation with the runs of its turns and the runs that those started. Does
     * nothing if it has no turns. This doesn't check who asks. See
     * {@link #delete(ConversationId, Consumer)}.
     */
    public void delete(ConversationId id) {
        delete(id, run -> { });
    }

    /**
     * Deletes a conversation, with whatever else the application keeps about its runs.
     *
     * <p>No new turn can start from then on. The latest turn is deleted first, and each run after
     * the runs that it started. The list of turns goes last, so if something fails halfway, call
     * this again to delete the rest. Two processes can delete the same conversation at once.
     *
     * <p>If the process of the latest turn ended before its run started, an entry without any
     * content is kept in that run's journal, so that it can't start any more.
     *
     * @param beforeRun is given each run just before it is deleted, to delete what belongs to it,
     *     such as its stored content. It can be given a run again when a deletion is repeated,
     *     and a turn's run that never started. If it throws, the deletion stops.
     * @throws UnsupportedOperationException if the store can't delete runs. Nothing is deleted.
     * @throws ConversationBusyException if the latest turn is running or paused, or its process
     *     ended. Nothing is deleted, unless the run started while the deletion did.
     */
    public void delete(ConversationId id, Consumer<RunId> beforeRun) {
        delete(id, null, beforeRun);
    }

    /**
     * Like {@link #delete(ConversationId, Consumer)}, but does nothing if the conversation has gone
     * on since the caller looked at it, or was deleted.
     *
     * @param latest the run of the turn that must still be the latest
     * @return whether the conversation was deleted
     */
    public boolean deleteIfLatest(ConversationId id, RunId latest, Consumer<RunId> beforeRun) {
        return delete(id, Objects.requireNonNull(latest, "latest"), beforeRun);
    }

    private boolean delete(ConversationId id, RunId latest, Consumer<RunId> beforeRun) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(beforeRun, "beforeRun");
        RunDeletion.checkSupported(store);
        Deletion deletion = startDeleting(id, latest);
        if (deletion == null) {
            return false;
        }
        for (ConversationLog.Turn turn : deletion.turns().reversed()) {
            deleteTurn(id, turn, turn == deletion.turns().getLast(), beforeRun);
        }
        // Does nothing if another deletion was faster, even if the ID is in use again.
        store.deleteIfLast(ConversationLog.journal(id), deletion.marker());
        return true;
    }

    /** @param marker the last entry of the list of turns, which no turn can follow */
    private record Deletion(List<ConversationLog.Turn> turns, JournalEntry marker) {}

    /**
     * Makes sure that no turn can be added any more.
     *
     * @param latest the turn that must be the latest, or null for any
     * @return null if there is no such conversation, or another turn is the latest
     */
    private Deletion startDeleting(ConversationId id, RunId latest) {
        while (true) {
            List<JournalEntry> log = store.read(ConversationLog.journal(id));
            List<ConversationLog.Turn> turns = ConversationLog.turns(log);
            if (turns.isEmpty() || latest != null && !turns.getLast().run().equals(latest)) {
                return null;
            }
            if (turns.getLast().deleting()) {
                return new Deletion(turns, log.getLast());
            }
            RunId run = turns.getLast().run();
            checkFinished(id, run, store.read(run));
            try {
                return new Deletion(turns, ConversationLog.deleting(store, id, turns.getLast()));
            } catch (ConflictException e) {
                // A turn started meanwhile, or was marked as started. Look again.
            }
        }
    }

    private void deleteTurn(ConversationId id, ConversationLog.Turn turn, boolean latest,
            Consumer<RunId> beforeRun) {
        RunId run = turn.run();
        List<JournalEntry> journal = store.read(run);
        if (ConversationLog.isTurnOf(id, journal)) {
            checkFinished(id, run, journal);
            RunDeletion.delete(store, run, journal, beforeRun);
            return;
        }
        if (journal.isEmpty() && latest && !turn.started()) {
            try {
                ConversationLog.giveUp(store, null, run);
            } catch (ConflictException e) {
                List<JournalEntry> now = store.read(run);
                if (!now.isEmpty() && !now.getFirst().endsRun()) {
                    throw new ConversationBusyException(id, run, false);
                }
                // Another deletion did the same.
            }
        } else if (!journal.isEmpty() && !journal.getFirst().endsRun()) {
            // The turn never started, and the application used its ID for something else.
            return;
        }
        beforeRun.accept(run);
    }

    /** @param journal of a turn's run, which is empty if it never started or was deleted */
    private static void checkFinished(ConversationId id, RunId run, List<JournalEntry> journal) {
        if (ConversationLog.isTurnOf(id, journal) && !journal.getLast().endsRun()) {
            throw new ConversationBusyException(id, run, JournalCodec.decode(journal.getLast())
                    instanceof JournalEvent.RunPaused);
        }
    }
}
