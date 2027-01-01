// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.retention;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.internal.journal.ConversationLog;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.journal.RunDeletion;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Deletes finished runs and conversations, with the runs that they started and the content that was
 * saved for them. Nothing is deleted unless the application calls this.
 *
 * <pre>{@code
 * Retention retention = new Retention(store).withContent(contents);
 * RetentionReport report =
 *         retention.deleteFinishedBefore(Instant.now().minus(Duration.ofDays(30)));
 * }</pre>
 *
 * <p>A run that is running, paused or interrupted is always kept, and so is one that waits because
 * nobody knows whether a tool ran. To delete such a run, end it first, for example by resuming it
 * with a {@code Cancellation} that is already cancelled.
 *
 * <p>A run that another run started is deleted with that run, and a turn with its conversation,
 * once the latest turn is old enough: later turns need the earlier ones.
 *
 * <p>A run can end while one that it started still runs, because a tool didn't stop. It is then kept
 * until the other has written nothing for 10 minutes.
 *
 * <p>If a deletion stops halfway, because something fails or the process ends, call it again: it
 * deletes the rest. Several processes can delete at the same time.
 *
 * <p><b>Runs that a server started must be deleted through that server's {@code retention()}.</b>
 * The server keeps the input and events of its runs as well, and has to remember that the run is
 * gone: a client that repeats its request would otherwise start it again.
 */
public final class Retention {

    private static final int PAGE = 1000;
    /** After this time without an entry, a nested run whose caller has ended isn't running. */
    private static final Duration SILENT_FOR = Duration.ofMinutes(10);
    private static final String RUN_FINISHED = "run_finished";

    private final RunStore store;
    private final List<ContentStore> contents;
    private final Consumer<RunId> beforeRun;
    private final Consumer<RetentionDecision> listener;
    private final boolean dryRun;

    /** @param store the store of the agents and graphs whose runs are to be deleted */
    public Retention(RunStore store) {
        this(Objects.requireNonNull(store, "store"), List.of(), run -> { }, decision -> { }, false);
    }

    private Retention(RunStore store, List<ContentStore> contents, Consumer<RunId> beforeRun,
            Consumer<RetentionDecision> listener, boolean dryRun) {
        this.store = store;
        this.contents = contents;
        this.beforeRun = beforeRun;
        this.listener = listener;
        this.dryRun = dryRun;
    }

    /**
     * Also deletes what the runs saved in this store. Name the content store of every agent whose
     * runs are in the run store, including agents that are called by others: this can be called
     * more than once.
     */
    public Retention withContent(ContentStore value) {
        List<ContentStore> all = new ArrayList<>(contents);
        all.add(Objects.requireNonNull(value, "content"));
        return new Retention(store, List.copyOf(all), beforeRun, listener, dryRun);
    }

    /**
     * Gives every run to {@code value} just before its content and journal are deleted, to delete
     * what the application keeps about it. It can be given a run again when a deletion is repeated.
     * If it throws, the deletion stops.
     */
    public Retention withBeforeRun(Consumer<RunId> value) {
        return new Retention(store, contents, Objects.requireNonNull(value, "beforeRun"),
                listener, dryRun);
    }

    /** Tells {@code value} about each run or conversation that is deleted or kept. */
    public Retention withListener(Consumer<RetentionDecision> value) {
        return new Retention(store, contents, beforeRun,
                Objects.requireNonNull(value, "listener"), dryRun);
    }

    /** Only finds out what would be deleted. */
    public Retention dryRun() {
        return new Retention(store, contents, beforeRun, listener, true);
    }

    /**
     * Deletes one finished run. It is kept if it is a turn of a conversation, or if the store still
     * has the run that started it. The report says so.
     *
     * @throws UnsupportedOperationException if the store can't delete runs
     */
    public RetentionReport deleteRun(RunId run) {
        Objects.requireNonNull(run, "run");
        RunDeletion.checkSupported(store);
        Tally tally = new Tally();
        decide(run, null, tally);
        return tally.report();
    }

    /**
     * Deletes one conversation, unless its latest turn hasn't finished. This doesn't check who asks.
     *
     * @throws UnsupportedOperationException if the store can't delete runs
     */
    public RetentionReport deleteConversation(ConversationId id) {
        Objects.requireNonNull(id, "id");
        RunDeletion.checkSupported(store);
        Tally tally = new Tally();
        List<ConversationLog.Turn> turns;
        try {
            turns = ConversationLog.turns(store, id);
        } catch (IllegalArgumentException e) {
            tally.keep(null, id, KeptReason.UNREADABLE);
            return tally.report();
        }
        if (turns.isEmpty()) {
            tally.keep(null, id, KeptReason.UNKNOWN);
        } else {
            deleteConversation(id, turns, null, null, tally);
        }
        return tally.report();
    }

    /**
     * Deletes every run that finished before a time, and every conversation whose latest turn did.
     * First it finishes deletions of conversations that stopped halfway, however old they are.
     *
     * <p>Runs are looked up a page at a time, so there can be any number of them. If the store is a
     * {@code PostgresRunStore}, read there which index this needs.
     *
     * <p>The report doesn't count runs that haven't finished, which are not looked at.
     *
     * @throws UnsupportedOperationException if the store can't list or delete runs. Nothing is
     *     deleted. The application can then pass the IDs it knows to {@link #deleteRun} and
     *     {@link #deleteConversation}.
     */
    public RetentionReport deleteFinishedBefore(Instant before) {
        Objects.requireNonNull(before, "before");
        RunDeletion.checkSupported(store);
        Tally tally = new Tally();
        // Any that there are, even if the clock of the process that wrote them is ahead.
        forEach(ConversationLog.DELETING, Instant.now().plus(Duration.ofDays(1)),
                log -> finishDeleting(log, tally));
        forEach(RUN_FINISHED, before, run -> decide(run, before, tally));
        return tally.report();
    }

    private void forEach(String lastType, Instant before, Consumer<RunId> action) {
        JournalEnd last = null;
        while (true) {
            List<JournalEnd> page = store.listByLastEntry(lastType, before, last, PAGE);
            page.forEach(end -> action.accept(end.run()));
            if (page.size() < PAGE) {
                return;
            }
            last = page.getLast();
        }
    }

    private void finishDeleting(RunId log, Tally tally) {
        ConversationId id = ConversationLog.conversation(log);
        if (id == null) {
            return;
        }
        List<ConversationLog.Turn> turns;
        try {
            turns = ConversationLog.turns(store, id);
        } catch (IllegalArgumentException e) {
            tally.keep(null, id, KeptReason.UNREADABLE);
            return;
        }
        // Otherwise another process finished it, and the ID can be in use again.
        if (!turns.isEmpty() && turns.getLast().deleting()) {
            deleteConversation(id, turns, null, null, tally);
        }
    }

    /**
     * Deletes a run, or the conversation it is the latest turn of, or says why not.
     *
     * @param before the time that runs must have finished before, or null if the application asked
     *     for this run. A run that goes with another that is looked at too is then not mentioned.
     */
    private void decide(RunId run, Instant before, Tally tally) {
        List<JournalEntry> journal = store.read(run);
        if (journal.isEmpty()) {
            if (before == null) {
                tally.keep(run, null, KeptReason.UNKNOWN);
            }
            return;
        }
        switch (journal.getFirst().type()) {
            // The last is all that is left of a turn that was given up before its run started.
            case "run_started", "graph_started", RUN_FINISHED -> { }
            default -> {
                tally.keep(run, null, KeptReason.NOT_A_RUN);
                return;
            }
        }
        if (!journal.getLast().endsRun()) {
            tally.keep(run, null, KeptReason.NOT_FINISHED);
            return;
        }
        String parent;
        ConversationId conversation;
        List<ConversationLog.Turn> turns;
        try {
            JournalEvent start = JournalCodec.decode(journal.getFirst());
            parent = switch (start) {
                case JournalEvent.RunStarted started -> started.parentRunId();
                case JournalEvent.GraphStarted started -> started.parentRunId();
                default -> null;
            };
            String id = switch (start) {
                case JournalEvent.RunStarted started -> started.conversationId();
                case JournalEvent.RunFinished givenUp -> givenUp.givenUpIn();
                default -> null;
            };
            conversation = id == null ? null : new ConversationId(id);
            turns = conversation == null
                    ? List.of() : ConversationLog.turns(store, conversation);
        } catch (IllegalArgumentException e) {
            tally.keep(run, null, KeptReason.UNREADABLE);
            return;
        }
        if (parent != null && store.exists(new RunId(parent))) {
            if (before == null || !finishedBefore(new RunId(parent), before)) {
                tally.keep(run, null, KeptReason.STARTED_BY_RUN);
            }
        } else if (turns.stream().anyMatch(turn -> turn.run().equals(run))) {
            decideTurn(run, conversation, turns, before, tally);
        } else {
            deleteRun(run, journal, before, tally);
        }
    }

    private void deleteRun(RunId run, List<JournalEntry> journal, Instant before, Tally tally) {
        List<RunDeletion.Stored> runs;
        try {
            runs = RunDeletion.tree(store, run, journal);
        } catch (IllegalArgumentException e) {
            tally.keep(run, null, KeptReason.UNREADABLE);
            return;
        }
        if (isActive(runs, before)) {
            tally.keep(run, null, KeptReason.NOT_FINISHED);
        } else if (missesContentStore(runs)) {
            tally.keep(run, null, KeptReason.HAS_CONTENT);
        } else {
            if (!dryRun) {
                for (RunDeletion.Stored each : runs) {
                    deleteBelongings(each.run());
                    store.delete(each.run());
                }
            }
            tally.delete(run, null, runs.size());
        }
    }

    /**
     * Deletes the conversation that a run is a turn of, if it is the latest that ran and is old
     * enough. Otherwise a later turn decides.
     */
    private void decideTurn(RunId run, ConversationId id, List<ConversationLog.Turn> turns,
            Instant before, Tally tally) {
        if (before == null) {
            tally.keep(run, id, KeptReason.IN_CONVERSATION);
            return;
        }
        if (turns.getLast().deleting()) {
            return; // Another process is deleting it, or it was reported already.
        }
        if (!ran(run) && turns.stream().anyMatch(turn -> ran(turn.run()))) {
            return; // The run was given up before it started, so a turn that ran decides.
        }
        for (ConversationLog.Turn later : turns.reversed()) {
            if (later.run().equals(run)) {
                deleteConversation(id, turns, run, before, tally);
                return;
            }
            List<JournalEntry> end = store.readFromLast(later.run(), RUN_FINISHED);
            boolean old = isEndOfRun(end)
                    ? end.getFirst().at().isBefore(before)
                    // It never started. Its process could still be about to, if it is recent.
                    : later.at().isBefore(before) && (!end.isEmpty() || !store.exists(later.run()));
            if (!old) {
                tally.keep(run, id, KeptReason.IN_CONVERSATION);
                return;
            }
            if (isEndOfRun(end)) {
                return; // It is looked at itself.
            }
        }
    }

    private boolean ran(RunId run) {
        return isEndOfRun(store.readFromLast(run, RUN_FINISHED));
    }

    /** A turn that was given up before its run started has this entry too, but no other. */
    private static boolean isEndOfRun(List<JournalEntry> end) {
        return !end.isEmpty() && end.getFirst().sequence() > 0;
    }

    /** @param run the turn that led here, or null */
    private void deleteConversation(ConversationId id, List<ConversationLog.Turn> turns, RunId run,
            Instant before, Tally tally) {
        List<RunDeletion.Stored> runs = new ArrayList<>();
        boolean finished = true;
        try {
            for (ConversationLog.Turn turn : turns) {
                List<JournalEntry> journal = store.read(turn.run());
                if (ConversationLog.isTurnOf(id, journal)) {
                    runs.addAll(RunDeletion.tree(store, turn.run(), journal));
                    finished &= journal.getLast().endsRun();
                }
            }
        } catch (IllegalArgumentException e) {
            tally.keep(run, id, KeptReason.UNREADABLE);
            return;
        }
        KeptReason unfinished =
                before == null ? KeptReason.NOT_FINISHED : KeptReason.IN_CONVERSATION;
        if (!finished || isActive(runs, before)) {
            tally.keep(run, id, unfinished);
            return;
        }
        if (missesContentStore(runs)) {
            tally.keep(run, id, KeptReason.HAS_CONTENT);
            return;
        }
        if (!dryRun) {
            try {
                if (!new Conversations(store).deleteIfLatest(
                        id, turns.getLast().run(), this::deleteBelongings)) {
                    // It went on meanwhile, or another process deleted it.
                    tally.keep(run, id, unfinished);
                    return;
                }
            } catch (ConversationBusyException e) {
                tally.keep(run, id, unfinished);
                return;
            }
        }
        if (!dryRun && before != null) {
            turns.forEach(turn -> deleteGivenUp(turn.run(), before));
        }
        tally.delete(null, id, runs.size());
    }

    /**
     * Deletes what kept a turn from starting after it was given up, once it is old. If this is cut
     * short, the next deletion finds it by its age.
     */
    private void deleteGivenUp(RunId run, Instant before) {
        List<JournalEntry> journal = store.read(run);
        if (!journal.isEmpty() && journal.getFirst().endsRun()
                && journal.getFirst().at().isBefore(before)) {
            store.deleteIfLast(run, journal.getLast());
        }
    }

    /** What is found through the journal goes before it. */
    private void deleteBelongings(RunId run) {
        beforeRun.accept(run);
        contents.forEach(content -> content.delete(run));
    }

    private boolean finishedBefore(RunId run, Instant before) {
        List<JournalEntry> end = store.readFromLast(run, RUN_FINISHED);
        return !end.isEmpty() && end.getFirst().at().isBefore(before);
    }

    /**
     * Whether a run below a finished one can still be running: a run that ends doesn't wait for a
     * tool that doesn't stop. Nothing can resume it, so it has stopped if it is silent for long.
     */
    private static boolean isActive(List<RunDeletion.Stored> runs, Instant before) {
        Instant silent = Instant.now().minus(SILENT_FOR);
        Instant since = before != null && before.isBefore(silent) ? before : silent;
        return runs.stream().anyMatch(run -> !run.ended() && !run.lastEntry().isBefore(since));
    }

    private boolean missesContentStore(List<RunDeletion.Stored> runs) {
        return contents.isEmpty() && runs.stream().anyMatch(RunDeletion.Stored::savedContent);
    }

    /** Counts, so that memory doesn't grow with the number of runs. */
    private final class Tally {

        private final Map<KeptReason, Long> kept = new EnumMap<>(KeptReason.class);
        private long runs;
        private long conversations;

        void delete(RunId run, ConversationId conversation, long count) {
            runs += count;
            conversations += conversation == null ? 0 : 1;
            listener.accept(new RetentionDecision(run, conversation, count, null));
        }

        void keep(RunId run, ConversationId conversation, KeptReason reason) {
            kept.merge(reason, 1L, Long::sum);
            listener.accept(new RetentionDecision(run, conversation, 0, reason));
        }

        RetentionReport report() {
            return new RetentionReport(runs, conversations, kept);
        }
    }
}
