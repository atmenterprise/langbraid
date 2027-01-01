// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;

/**
 * What the server keeps about its runs, in a run store so that it survives a restart. It writes
 * journals with IDs under {@code langbraid-server/}, apart from the runs' own:
 *
 * <ul>
 *   <li>{@code langbraid-server/run/<id>}: who started the run, with what, then every event a
 *       client can be sent again. An event's ID is its position in this journal.
 *   <li>{@code langbraid-server/key/<hash>}, or {@code tenant-key} for a user with a tenant: the
 *       run that a user's idempotency key started. The store's check that a journal is written
 *       only once makes the key's first use win.
 * </ul>
 *
 * <p>A run that is deleted keeps its key's journal, with a {@code server_run_deleted} entry.
 * Without it, a client that retries with the key would run the same request again. For a run in a
 * conversation, that journal has a hash of the request but not its input.
 */
public final class ServerLog {

    static final String PREFIX = "langbraid-server/";
    private static final int FORMAT_VERSION = 1;
    private static final String ACCEPTED = "server_run_accepted";
    private static final String EVENT = "server_event";
    private static final String KEY = "server_idempotency_key";
    private static final String DELETED = "server_run_deleted";

    /**
     * A run the server accepted.
     *
     * @param requestHash identifies the request that started it
     * @param conversation the ID that the client gave the run's conversation, or null
     * @param keyLog the journal of the idempotency key that started it, or null if there was none
     *     or the run is from before 0.1.2
     */
    public record Accepted(RunInfo info, String inputJson, String requestHash,
            String conversation, String keyLog) {

        Accepted withInput(String value) {
            return new Accepted(info, value, requestHash, conversation, keyLog);
        }
    }

    /**
     * What an idempotency key was first used for.
     *
     * @param deleted whether the run has been deleted since
     */
    record Claim(Accepted run, boolean deleted) {}

    private final RunStore store;

    public ServerLog(RunStore store) {
        this.store = store;
    }

    /** Records who started a run, before it starts. Does nothing if that's already recorded. */
    void accept(Accepted run) {
        ObjectNode data = encode(run);
        if (run.keyLog() != null) {
            data.put("key", run.keyLog());
        }
        try {
            store.append(runLog(run.info().id().value()), 0, List.of(entry(0, ACCEPTED, data)));
        } catch (ConflictException e) {
            // Another request recorded it first.
        }
    }

    /** Returns the run, or null if the server never accepted it. */
    Accepted accepted(String runId) {
        if (!isRunId(runId)) {
            return null;
        }
        List<JournalEntry> journal = store.read(runLog(runId));
        if (journal.isEmpty() || !journal.getFirst().type().equals(ACCEPTED)) {
            return null;
        }
        JsonNode data = ServerJson.read(journal.getFirst().dataJson());
        return decode(data, data.path("key").asText(null));
    }

    /**
     * Records that the run's key started it, unless the key already started another.
     *
     * @return the run the key started first: this one, or an earlier one
     */
    Claim claim(Accepted run) {
        ObjectNode data = encode(run);
        if (run.conversation() != null) {
            // A retry sends it again, and deleting the conversation must leave nothing said in it.
            data.remove("input");
        }
        try {
            store.append(new RunId(run.keyLog()), 0, List.of(entry(0, KEY, data)));
            return new Claim(run, false);
        } catch (ConflictException e) {
            return claimed(run.keyLog());
        }
    }

    /** What the key was first used for, or null if it wasn't. */
    Claim claimed(String keyLog) {
        List<JournalEntry> journal = store.read(new RunId(keyLog));
        return journal.isEmpty() ? null : new Claim(
                decode(ServerJson.read(journal.getFirst().dataJson()), keyLog),
                journal.getLast().type().equals(DELETED));
    }

    /**
     * Finds out whether the store can delete, by deleting a run that it doesn't have.
     *
     * @throws UnsupportedOperationException if it can't
     */
    void checkCanDelete() {
        store.delete(runLog(RunId.random().value()));
    }

    /**
     * Deletes what the server keeps about a run, before the run itself is deleted. Nothing can
     * start the run again after that: the server no longer knows it, and its key stays used.
     */
    void delete(String runId) {
        Accepted run = accepted(runId);
        if (run == null) {
            return;
        }
        if (run.keyLog() != null) {
            try {
                store.append(new RunId(run.keyLog()), 1,
                        List.of(entry(1, DELETED, ServerJson.object())));
            } catch (ConflictException e) {
                // An earlier attempt recorded it.
            }
        }
        store.delete(runLog(runId));
    }

    /** Deletes what the server keeps about a run that never started. Its key can still start it. */
    void discard(String runId) {
        store.delete(runLog(runId));
    }

    /** Whether the run wrote any events, which it only does once it has started. */
    boolean hasEvents(String runId) {
        return nextEventId(runId) > 1;
    }

    /** The events a client can be sent again, oldest first. */
    public List<ObjectNode> events(String runId) {
        List<JournalEntry> journal = store.read(runLog(runId));
        List<ObjectNode> events = new ArrayList<>();
        for (JournalEntry entry : journal) {
            if (entry.type().equals(EVENT)) {
                events.add((ObjectNode) ServerJson.read(entry.dataJson()));
            }
        }
        return events;
    }

    /** The ID the run's next event gets. */
    long nextEventId(String runId) {
        return store.read(runLog(runId)).size();
    }

    /** Keeps an event, whose {@code id} must be the ID that {@link #nextEventId} gave. */
    void add(String runId, long id, ObjectNode event) {
        store.append(runLog(runId), id, List.of(entry(id, EVENT, event)));
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Leaves out what the run doesn't have, as before 0.1.2. */
    private static ObjectNode encode(Accepted run) {
        ObjectNode data = ServerJson.object()
                .put("runId", run.info().id().value())
                .put("target", run.info().target())
                .put("owner", run.info().owner())
                .put("input", run.inputJson())
                .put("requestHash", run.requestHash());
        if (run.info().tenant() != null) {
            data.put("tenant", run.info().tenant());
        }
        if (run.conversation() != null) {
            data.put("conversation", run.conversation());
        }
        return data;
    }

    private static Accepted decode(JsonNode data, String keyLog) {
        return new Accepted(new RunInfo(new RunId(data.path("runId").asText()),
                data.path("target").asText(), data.path("owner").asText(),
                data.path("tenant").asText(null)),
                data.path("input").asText(), data.path("requestHash").asText(),
                data.path("conversation").asText(null), keyLog);
    }

    /** Run IDs come from clients, so only those that look like the server's own are used. */
    private static boolean isRunId(String runId) {
        return runId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private static RunId runLog(String runId) {
        return new RunId(PREFIX + "run/" + runId);
    }

    /** The ID of the journal of a caller's idempotency key. */
    static String keyLog(Caller caller, String key) {
        String tenant = caller.tenant();
        return tenant == null
                ? PREFIX + "key/" + hash(caller.user() + "\n" + key)
                // The tenant's length keeps any two callers apart, whatever their names contain.
                : PREFIX + "tenant-key/" + hash(tenant.length() + ":" + tenant + "\n"
                        + caller.user() + "\n" + key);
    }

    private static JournalEntry entry(long sequence, String type, JsonNode data) {
        return new JournalEntry(sequence, Instant.now().truncatedTo(ChronoUnit.MICROS),
                FORMAT_VERSION, type, ServerJson.write(data));
    }
}
