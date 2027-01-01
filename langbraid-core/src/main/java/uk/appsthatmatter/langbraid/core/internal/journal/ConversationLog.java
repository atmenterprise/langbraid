// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * Lists a conversation's turns, in the same store as their runs. Its journal has the ID
 * {@code langbraid-conversation/<id>}, apart from the runs' own, and three kinds of entry:
 *
 * <ul>
 *   <li>{@code conversation_turn}: written before the turn's run starts, so that no run can be
 *       missing from its conversation. The store's check that a position is written only once
 *       lets one of two turns started together win.
 *   <li>{@code conversation_turn_started}: written once the run's first entry is saved. If the
 *       run is missing later, this tells a run that was deleted from one that never started.
 *   <li>{@code conversation_deleting}: written before anything of the conversation is deleted, so
 *       that no turn can join it any more. It is always the last entry.
 * </ul>
 *
 * <p>Each turn repeats the conversation's owner and says which turn it continues from, so the
 * last one is all that a new turn needs. {@code InMemoryRunStore} reads the entries too.
 *
 * <p>{@code Conversations.delete} deletes the runs it lists first and the log last. If that stops
 * halfway, the log still says what is left to delete.
 */
public final class ConversationLog {

    private static final String PREFIX = "langbraid-conversation/";
    private static final int FORMAT_VERSION = 1;
    private static final String TURN = "conversation_turn";
    private static final String STARTED = "conversation_turn_started";
    /** The last entry of a conversation whose deletion has started. */
    public static final String DELETING = "conversation_deleting";

    /**
     * @param position the entry's position in the log
     * @param previous the completed turn that this one continues from, or null
     * @param started whether the log says that the run's first entry was saved
     * @param deleting whether the conversation is being deleted. Only set on its last turn.
     */
    public record Turn(
            long position,
            RunId run,
            RunId previous,
            String user,
            String tenant,
            String agentName,
            Instant at,
            boolean started,
            boolean deleting) {

        /** The position of the next turn after this one, if it is the last. */
        public long next() {
            return position + (started ? 2 : 1);
        }
    }

    private ConversationLog() {}

    /** The ID of the conversation's journal. */
    public static RunId journal(ConversationId conversation) {
        return new RunId(PREFIX + conversation);
    }

    /** The conversation whose journal has this ID, or null if it isn't one's. */
    public static ConversationId conversation(RunId journal) {
        return journal.value().startsWith(PREFIX)
                ? new ConversationId(journal.value().substring(PREFIX.length())) : null;
    }

    /** Every turn, oldest first. */
    public static List<Turn> turns(RunStore store, ConversationId conversation) {
        return turns(store.read(journal(conversation)));
    }

    /** The latest turn, or null if the conversation is new. */
    public static Turn last(RunStore store, ConversationId conversation) {
        List<Turn> turns = turns(store.readFromLast(journal(conversation), TURN));
        return turns.isEmpty() ? null : turns.getLast();
    }

    /**
     * Adds a turn at a position.
     *
     * @throws ConflictException if another turn was added first
     */
    public static void add(RunStore store, ConversationId conversation, long position, RunId run,
            RunId previous, String user, String tenant, String agentName) {
        ObjectNode data = Json.object().put("runId", run.value());
        put(data, "previousRunId", previous == null ? null : previous.value());
        put(data, "user", user);
        put(data, "tenant", tenant);
        put(data, "agentName", agentName);
        store.append(journal(conversation), position, List.of(entry(position, TURN, data)));
    }

    /** Records that the run of the turn at this position has its first entry. */
    public static void started(
            RunStore store, ConversationId conversation, long position, RunId run) {
        long next = position + 1;
        store.append(journal(conversation), next, List.of(
                entry(next, STARTED, Json.object().put("runId", run.value()))));
    }

    /**
     * Records that the conversation is being deleted, after its last turn.
     *
     * @return the entry that says so
     * @throws ConflictException if another turn, or another deletion, was added first
     */
    public static JournalEntry deleting(RunStore store, ConversationId conversation, Turn last) {
        JournalEntry entry = entry(last.next(), DELETING, Json.object());
        store.append(journal(conversation), last.next(), List.of(entry));
        return entry;
    }

    /**
     * Ends the journal of a turn's run that never started, so that it can't start any more.
     *
     * @param conversation the conversation that goes on and lists the turn, or null if it is being
     *     deleted
     * @throws ConflictException if it has started after all
     */
    public static void giveUp(RunStore store, ConversationId conversation, RunId run) {
        store.append(run, 0, List.of(JournalCodec.encode(0, Instant.now(),
                new JournalEvent.RunFinished(
                        RunStatus.CANCELLED, null, null, null, Usage.NONE, null,
                        conversation == null ? null : conversation.value()))));
    }

    /**
     * Whether this is the journal of an agent's run that belongs to the conversation, or what
     * {@link JournalCodec#readLatestSegment} returned for it.
     */
    public static boolean isTurnOf(ConversationId conversation, List<JournalEntry> journal) {
        // The journal of a turn that was given up before it started has only an end.
        if (journal.isEmpty() || journal.getFirst().endsRun()) {
            return false;
        }
        String belongsTo = switch (JournalCodec.decode(journal.getFirst())) {
            case JournalEvent.RunStarted run -> run.conversationId();
            case JournalEvent.SegmentStarted segment -> segment.run().conversationId();
            default -> null;
        };
        return conversation.value().equals(belongsTo);
    }

    /** Every turn in the entries of a conversation's journal, oldest first. */
    public static List<Turn> turns(List<JournalEntry> entries) {
        List<Turn> turns = new ArrayList<>();
        for (JournalEntry entry : entries) {
            if (entry.formatVersion() != FORMAT_VERSION) {
                throw new IllegalArgumentException("Cannot read conversation entry "
                        + entry.type() + " version " + entry.formatVersion());
            }
            switch (entry.type()) {
                case TURN -> {
                    JsonNode data = Json.parse(entry.dataJson());
                    String previous = text(data, "previousRunId");
                    turns.add(new Turn(entry.sequence(), new RunId(text(data, "runId")),
                            previous == null ? null : new RunId(previous), text(data, "user"),
                            text(data, "tenant"), text(data, "agentName"), entry.at(), false, false));
                }
                case STARTED -> {
                    Turn turn = turns.removeLast();
                    turns.add(new Turn(turn.position(), turn.run(), turn.previous(), turn.user(),
                            turn.tenant(), turn.agentName(), turn.at(), true, false));
                }
                case DELETING -> {
                    Turn turn = turns.removeLast();
                    turns.add(new Turn(turn.position(), turn.run(), turn.previous(), turn.user(),
                            turn.tenant(), turn.agentName(), turn.at(), turn.started(), true));
                }
                default -> throw new IllegalArgumentException(
                        "Cannot read conversation entry " + entry.type());
            }
        }
        return turns;
    }

    private static void put(ObjectNode data, String name, String value) {
        if (value != null) {
            data.put(name, value);
        }
    }

    private static String text(JsonNode data, String name) {
        return data.path(name).asText(null);
    }

    private static JournalEntry entry(long sequence, String type, JsonNode data) {
        return new JournalEntry(sequence, Instant.now().truncatedTo(ChronoUnit.MICROS),
                FORMAT_VERSION, type, Json.write(data));
    }
}
