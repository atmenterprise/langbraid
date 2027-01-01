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
 * Reads and deletes the conversations in a store.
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
     * this again to delete the rest. Don't delete the same conversation twice at once.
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
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(beforeRun, "beforeRun");
        RunDeletion.checkSupported(store);
        List<ConversationLog.Turn> turns = startDeleting(id);
        if (turns.isEmpty()) {
            return;
        }
        for (ConversationLog.Turn turn : turns.reversed()) {
            deleteTurn(id, turn, turn == turns.getLast(), beforeRun);
        }
        // Empty or without the mark if another deletion was faster, and the ID is in use again.
        List<ConversationLog.Turn> left = ConversationLog.turns(store, id);
        if (!left.isEmpty() && left.getLast().deleting()) {
            store.delete(ConversationLog.journal(id));
        }
    }

    /** Makes sure that no turn can be added any more, and returns those there are. */
    private List<ConversationLog.Turn> startDeleting(ConversationId id) {
        while (true) {
            List<ConversationLog.Turn> turns = ConversationLog.turns(store, id);
            if (turns.isEmpty() || turns.getLast().deleting()) {
                return turns;
            }
            RunId latest = turns.getLast().run();
            checkFinished(id, latest, store.read(latest));
            try {
                ConversationLog.deleting(store, id, turns.getLast());
                return turns;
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
                ConversationLog.giveUp(store, run);
            } catch (ConflictException e) {
                throw new ConversationBusyException(id, run, false);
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
