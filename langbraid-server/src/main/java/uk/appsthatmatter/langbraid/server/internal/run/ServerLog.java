// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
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
 *       run that a user's idempotency key started, with a hash of the request. The store's check
 *       that a journal is written only once makes the key's first use win. 0.1.1 kept the input
 *       here too.
 *   <li>{@code langbraid-server/deleted/key/<hash>}, or {@code deleted/tenant-key}: the same for a
 *       run that was deleted, and it counts instead of the one above. Without it, a client that
 *       retries with the key would run the same request again. Entries can't be changed, so
 *       this is how the input that 0.1.1 kept is removed without ever setting the key free.
 * </ul>
 *
 * <p>A deletion writes the {@code deleted} journal first, then deletes the key's and the run's, and
 * the run itself goes last. Retention forgets the {@code deleted} journals after a time.
 */
public final class ServerLog {

    static final String PREFIX = "langbraid-server/";
    private static final int FORMAT_VERSION = 1;
    private static final String ACCEPTED = "server_run_accepted";
    private static final String EVENT = "server_event";
    private static final String KEY = "server_idempotency_key";
    private static final String DELETED = "server_run_deleted";
    /** In a key's entry since 0.1.2, instead of {@code requestHash}. */
    private static final String KEY_REQUEST_HASH = "keyRequestHash";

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

    /** How long a run takes at most, in the normal case, to be accepted once its key is used. */
    private static final Duration KEY_BEFORE_RUN = Duration.ofMinutes(1);
    private static final int PAGE = 200;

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
        // A retry sends the input again, and deleting the run must leave nothing of it.
        ObjectNode data = encode(run);
        data.remove("input");
        // 0.1.1 would start a run that has no input here with an empty one. It refuses a key if the
        // request's hash isn't the one it expects, so it must not find it.
        data.remove("requestHash");
        data.put(KEY_REQUEST_HASH, run.requestHash());
        RunId keyLog = new RunId(run.keyLog());
        while (true) {
            try {
                store.append(keyLog, 0, List.of(entry(0, KEY, data)));
            } catch (ConflictException e) {
                Claim first = claimed(run.keyLog());
                if (first != null) {
                    return first;
                }
                continue; // It was forgotten meanwhile.
            }
            // The key can have been free only because its run was being deleted.
            Claim deleted = deletedClaim(run.keyLog());
            if (deleted == null) {
                return new Claim(run, false);
            }
            store.delete(keyLog);
            return deleted;
        }
    }

    /** What the key was first used for, or null if it wasn't. */
    Claim claimed(String keyLog) {
        Claim deleted = deletedClaim(keyLog);
        if (deleted != null) {
            return deleted;
        }
        List<JournalEntry> journal = store.read(new RunId(keyLog));
        if (journal.isEmpty()) {
            // A deletion can have moved it between the two reads.
            return deletedClaim(keyLog);
        }
        JsonNode data = ServerJson.read(journal.getFirst().dataJson());
        Accepted run = decode(data, keyLog);
        // 0.1.1 kept the input. Its runs don't say which key started them, so deleting one can leave
        // the key. Without the run's own entry, it must not start again.
        return new Claim(run, data.has("input") && !store.exists(runLog(run.info().id().value())));
    }

    /**
     * Whether the key that started the run no longer stands for it, because the run was deleted,
     * even if the key was forgotten or used again since. The run must then not start.
     */
    boolean isKeyGone(Accepted run) {
        if (run.keyLog() == null) {
            return false;
        }
        Claim claim = claimed(run.keyLog());
        return claim == null || claim.deleted()
                || !claim.run().info().id().equals(run.info().id());
    }

    private Claim deletedClaim(String keyLog) {
        List<JournalEntry> journal = store.read(deletedKey(keyLog));
        return journal.isEmpty() ? null : new Claim(
                decode(ServerJson.read(journal.getFirst().dataJson()), keyLog), true);
    }

    /** Makes the key answer that its run was deleted, and removes everything else about it. */
    private void markDeleted(String keyLog, Accepted run) {
        ObjectNode data = ServerJson.object()
                .put("runId", run.info().id().value())
                .put("target", run.info().target())
                .put("requestHash", run.requestHash());
        try {
            store.append(deletedKey(keyLog), 0, List.of(entry(0, DELETED, data)));
        } catch (ConflictException e) {
            // An earlier attempt, or another process, wrote it.
        }
        store.delete(new RunId(keyLog));
    }

    /**
     * Finds out whether the store can delete, by deleting a run that it doesn't have.
     *
     * @throws UnsupportedOperationException if it can't
     */
    void checkCanDelete() {
        store.delete(runLog(RunId.random().value()));
    }

    /** @throws UnsupportedOperationException if the store can't list its journals */
    void checkCanList() {
        store.listByLastEntry(KEY, Instant.EPOCH, null, 1);
    }

    /**
     * Deletes what the server keeps about a run, before the run itself is deleted. Nothing can
     * start the run again after that: the server no longer knows it, and its key stays used.
     *
     * @param findKey whether to look for the key if the run doesn't say, as before 0.1.2
     */
    void delete(String runId, boolean findKey) {
        Accepted run = accepted(runId);
        if (run == null) {
            return;
        }
        if (run.keyLog() != null) {
            markDeleted(run.keyLog(), run);
        } else if (findKey) {
            markOldKey(run);
        }
        store.delete(runLog(runId));
    }

    /** The key was written just before the run's own entry. */
    private void markOldKey(Accepted run) {
        String runId = run.info().id().value();
        Instant at = store.read(runLog(runId)).getFirst().at();
        JournalEnd start = new JournalEnd(new RunId(""), at.minus(KEY_BEFORE_RUN));
        try {
            forEach(KEY, at.plusSeconds(1), start, (keyLog, entry) -> {
                Accepted used = decode(ServerJson.read(entry.dataJson()), keyLog.value());
                if (used.info().id().value().equals(runId)) {
                    markDeleted(keyLog.value(), used);
                }
            });
        } catch (UnsupportedOperationException e) {
            // The key still can't start the run again, but its entry keeps the input.
        }
    }

    /**
     * Cleans up the keys whose run the server doesn't know and that aren't marked as deleted. If
     * 0.1.1 wrote one, with the input, its run was probably deleted, so it is marked now. Any other
     * run never started, such as a turn that was refused: its key can still start it for a while,
     * and is then forgotten.
     *
     * @param usedBefore marks keys first used before this
     * @param neverStartedBefore forgets keys first used before this, and before {@code usedBefore}
     * @param locks the lock of each run, by its ID
     */
    void cleanKeysOfMissingRuns(Instant usedBefore, Instant neverStartedBefore,
            Function<String, Object> locks) {
        // A run that is about to be accepted is missing too.
        Instant settled = Instant.now().minus(KEY_BEFORE_RUN);
        forEach(KEY, usedBefore, null, (keyLog, entry) -> {
            JsonNode data = ServerJson.read(entry.dataJson());
            Accepted used = decode(data, keyLog.value());
            String runId = used.info().id().value();
            synchronized (locks.apply(runId)) {
                if (store.exists(runLog(runId))) {
                    return;
                }
                if (data.has("input")) {
                    markDeleted(keyLog.value(), used);
                } else if (entry.at().isBefore(neverStartedBefore)
                        && entry.at().isBefore(settled)) {
                    store.deleteIfLast(keyLog, entry);
                }
            }
        });
    }

    /** Forgets the keys of runs that were deleted before a time. They can then be used again. */
    void forgetDeletedKeys(Instant before) {
        // Only if it is still the same entry: the key can be in use again.
        forEach(DELETED, before, null, store::deleteIfLast);
    }

    private void forEach(String lastType, Instant before, JournalEnd start,
            BiConsumer<RunId, JournalEntry> action) {
        JournalEnd last = start;
        while (true) {
            List<JournalEnd> page = store.listByLastEntry(lastType, before, last, PAGE);
            for (JournalEnd end : page) {
                List<JournalEntry> journal = store.read(end.run());
                if (end.run().value().startsWith(PREFIX) && !journal.isEmpty()
                        && journal.getLast().type().equals(lastType)
                        && journal.getLast().at().isBefore(before)) {
                    action.accept(end.run(), journal.getLast());
                }
            }
            if (page.size() < PAGE) {
                return;
            }
            last = page.getLast();
        }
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
                data.path("input").asText(),
                data.path(data.has(KEY_REQUEST_HASH) ? KEY_REQUEST_HASH : "requestHash").asText(),
                data.path("conversation").asText(null), keyLog);
    }

    /** Run IDs come from clients, so only those that look like the server's own are used. */
    private static boolean isRunId(String runId) {
        return runId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private static RunId runLog(String runId) {
        return new RunId(PREFIX + "run/" + runId);
    }

    /** @param keyLog starts with {@link #PREFIX} */
    private static RunId deletedKey(String keyLog) {
        return new RunId(PREFIX + "deleted/" + keyLog.substring(PREFIX.length()));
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
