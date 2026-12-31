// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.internal.journal.ConversationLog;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * A run that is about to join a conversation as its next turn. The turn is added to the
 * conversation's log before the run writes anything.
 *
 * <p>If the process ends in between, the log's last turn has no run, and looks the same as one
 * that another process is just starting. The next turn then ends that run's journal before it
 * starts, so that the other process, if there is one, gets a {@link ConflictException} instead
 * of running at the same time.
 */
final class NewTurn {

    private final RunStore store;
    private final ConversationId conversation;
    private final RunId run;
    private final Identity identity;
    /** Where the log has, or will have, this turn. */
    private final long position;
    private final boolean logged;
    private final RunId previous;
    /** A turn that was logged but never started, or null. */
    private final RunId abandoned;
    private final EarlierTurns earlier;

    private NewTurn(RunStore store, ConversationId conversation, RunId run, Identity identity,
            long position, boolean logged, RunId previous, RunId abandoned) {
        this.store = store;
        this.conversation = conversation;
        this.run = run;
        this.identity = identity;
        this.position = position;
        this.logged = logged;
        this.previous = previous;
        this.abandoned = abandoned;
        this.earlier = EarlierTurns.load(store, conversation, previous);
    }

    /**
     * Checks that the conversation can take the turn, without writing anything.
     *
     * @throws ConversationAccessException if it belongs to another user or tenant
     * @throws ConversationBusyException if its latest turn hasn't finished
     * @throws MissingTurnException if the store no longer has an earlier turn
     * @throws ConflictException if the store already has a run with this ID
     */
    static NewTurn check(
            RunStore store, ConversationId conversation, RunId run, Identity identity) {
        ConversationLog.Turn last = ConversationLog.last(store, conversation);
        if (last == null) {
            checkUnused(store, run);
            return new NewTurn(store, conversation, run, identity, 0, false, null, null);
        }
        if (!Objects.equals(last.user(), identity.user())
                || !Objects.equals(last.tenant(), identity.tenant())) {
            throw new ConversationAccessException(conversation);
        }
        List<JournalEntry> journal = store.read(last.run());
        if (ConversationLog.isTurnOf(conversation, journal)) {
            RunId previous = switch (JournalCodec.decode(journal.getLast())) {
                case JournalEvent.RunFinished finished ->
                        finished.status() == RunStatus.COMPLETED ? last.run() : last.previous();
                case JournalEvent.RunPaused paused ->
                        throw new ConversationBusyException(conversation, last.run(), true);
                default -> throw new ConversationBusyException(conversation, last.run(), false);
            };
            checkUnused(store, run);
            return new NewTurn(
                    store, conversation, run, identity, last.next(), false, previous, null);
        }
        if (last.started()) {
            throw new MissingTurnException(conversation, last.run());
        }
        checkUnused(store, run);
        if (last.run().equals(run)) {
            // The application tries again with the ID that it chose before the process ended.
            return new NewTurn(store, conversation, run, identity, last.position(), true,
                    last.previous(), null);
        }
        return new NewTurn(store, conversation, run, identity, last.next(), false,
                last.previous(), journal.isEmpty() ? last.run() : null);
    }

    /** Otherwise the log would list someone else's run as this conversation's turn. */
    private static void checkUnused(RunStore store, RunId run) {
        if (store.exists(run)) {
            throw new ConflictException(run, 0, store.read(run).size());
        }
    }

    /**
     * Adds the turn to the log, before its run starts.
     *
     * @throws ConflictException if another turn started first
     */
    void log(String agentName) {
        if (abandoned != null) {
            store.append(abandoned, 0, List.of(JournalCodec.encode(0, Instant.now(),
                    new JournalEvent.RunFinished(
                            RunStatus.CANCELLED, null, null, null, Usage.NONE, null))));
        }
        if (!logged) {
            ConversationLog.add(store, conversation, position, run, previous,
                    identity.user(), identity.tenant(), agentName);
        }
    }

    /** Records that the run's first entry was saved. */
    void started() {
        try {
            ConversationLog.started(store, conversation, position, run);
        } catch (ConflictException e) {
            // The conversation was deleted meanwhile. The run itself is not affected.
        }
    }

    ConversationId conversation() {
        return conversation;
    }

    /** The completed run that this turn continues from, or null. */
    RunId previous() {
        return previous;
    }

    EarlierTurns earlier() {
        return earlier;
    }
}
