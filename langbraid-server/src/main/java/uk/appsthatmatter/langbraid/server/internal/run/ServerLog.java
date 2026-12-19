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
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;

/**
 * What the server keeps about its runs, in a run store so that it survives a restart. It writes
 * journals with IDs under {@code langbraid-server/}, apart from the runs' own:
 *
 * <ul>
 *   <li>{@code langbraid-server/run/<id>}: who started the run, with what, then every event a
 *       client can be sent again. An event's ID is its position in this journal.
 *   <li>{@code langbraid-server/key/<hash>}: the run that a user's idempotency key started. The
 *       store's check that a journal is written only once makes the key's first use win.
 * </ul>
 */
public final class ServerLog {

    static final String PREFIX = "langbraid-server/";
    private static final int FORMAT_VERSION = 1;
    private static final String ACCEPTED = "server_run_accepted";
    private static final String EVENT = "server_event";
    private static final String KEY = "server_idempotency_key";

    /** A run the server accepted. {@code requestHash} identifies the request that started it. */
    public record Accepted(RunInfo info, String inputJson, String requestHash) {}

    private final RunStore store;

    public ServerLog(RunStore store) {
        this.store = store;
    }

    /** Records who started a run, before it starts. Does nothing if that's already recorded. */
    void accept(Accepted run) {
        ObjectNode data = ServerJson.object()
                .put("runId", run.info().id().value())
                .put("target", run.info().target())
                .put("owner", run.info().owner())
                .put("input", run.inputJson())
                .put("requestHash", run.requestHash());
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
        return decode(ServerJson.read(journal.getFirst().dataJson()));
    }

    /**
     * Records that the user's key started this run, unless it already started another.
     *
     * @return the run the key started first: this one, or an earlier one
     */
    Accepted claim(String user, String key, Accepted run) {
        RunId log = keyLog(user, key);
        ObjectNode data = ServerJson.object()
                .put("runId", run.info().id().value())
                .put("target", run.info().target())
                .put("owner", run.info().owner())
                .put("input", run.inputJson())
                .put("requestHash", run.requestHash());
        try {
            store.append(log, 0, List.of(entry(0, KEY, data)));
            return run;
        } catch (ConflictException e) {
            return decode(ServerJson.read(store.read(log).getFirst().dataJson()));
        }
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

    private static Accepted decode(JsonNode data) {
        return new Accepted(new RunInfo(new RunId(data.path("runId").asText()),
                data.path("target").asText(), data.path("owner").asText()),
                data.path("input").asText(), data.path("requestHash").asText());
    }

    /** Run IDs come from clients, so only those that look like the server's own are used. */
    private static boolean isRunId(String runId) {
        return runId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private static RunId runLog(String runId) {
        return new RunId(PREFIX + "run/" + runId);
    }

    private static RunId keyLog(String user, String key) {
        return new RunId(PREFIX + "key/" + hash(user + "\n" + key));
    }

    private static JournalEntry entry(long sequence, String type, JsonNode data) {
        return new JournalEntry(sequence, Instant.now().truncatedTo(ChronoUnit.MICROS),
                FORMAT_VERSION, type, ServerJson.write(data));
    }
}
