// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.locks.LockSupport;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.server.access.Authenticator;

/**
 * Everything a server stored about a run that alice started with the idempotency key
 * {@link #KEY}, in each state that it can leave to a newer version.
 *
 * <p>{@code compat/run-rolling.sh} also compiles this class against the 0.1.1 release, so it may
 * use only what 0.1.1 has.
 */
final class StoredServerRuns {

    static final String KEY = "k1";
    static final String ORDER =
            "{\"target\":\"orders\",\"input\":{\"item\":\"tea\",\"draft\":\"\",\"notes\":[]}}";
    static final Authenticator USERS =
            Authenticator.tokens(Map.of("alice-token", "alice", "bob-token", "bob"));
    /** Written by 0.1.1. */
    static final Path FROM_V011 =
            Path.of("src", "test", "resources", "compat", "v0.1.1-server-runs.json");

    private StoredServerRuns() {}

    static LangbraidServer serve(Orders orders, RunStore store) {
        return LangbraidServer.builder().graph(orders.graph).authenticator(USERS).store(store)
                .bind("127.0.0.1", 0).start();
    }

    /** Runs the scenarios with the version in use, and saves everything in their stores. */
    static void write(Path file) {
        ObjectNode all = Http.JSON.createObjectNode();
        all.set("awaiting-decision", run(null, "awaiting_decision", false));
        all.set("completed", run(null, "awaiting_decision", true));
        all.set("interrupted", run("step_finished", "interrupted", false));
        all.set("only-the-key", run("server_idempotency_key", null, false));
        save(file, all);
    }

    static void save(Path file, JsonNode all) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, Http.JSON.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(all) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * @param lastType the process stops once it has saved an entry of this type, or never if null
     * @param status what the run's status must become, or null if it never starts
     */
    private static JsonNode run(String lastType, String status, boolean approve) {
        StoppingStore store = new StoppingStore(lastType);
        try (LangbraidServer server = serve(new Orders(store, 0), store)) {
            Http alice = new Http(server.uri(), "alice-token");
            JsonNode started =
                    alice.post("/v1/runs", ORDER, "Idempotency-Key", KEY).json();
            if (status != null) {
                String run = started.path("id").asText();
                JsonNode state = awaitStatus(alice, run, status);
                if (approve) {
                    assertEquals(202, alice.post("/v1/runs/" + run + "/decisions",
                            approval(state)).status());
                    awaitStatus(alice, run, "completed");
                    alice.events(run, null);
                }
            }
        }
        return store.save();
    }

    static JsonNode awaitStatus(Http user, String run, String status) {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        JsonNode json;
        do {
            json = user.get("/v1/runs/" + run).json();
            if (json.path("status").asText().equals(status)) {
                return json;
            }
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        } while (System.nanoTime() < until);
        throw new AssertionError("Run " + run + " is not " + status + ": " + json);
    }

    /** Approves the only call that the run waits for. */
    static String approval(JsonNode run) {
        assertEquals(1, run.path("pending").size(), run.toString());
        return "{\"decisions\":[{\"callId\":\"" + run.at("/pending/0/callId").asText()
                + "\",\"outcome\":\"approve\"}]}";
    }

    /** Returns a store with a scenario's journals, as they were written. */
    static InMemoryRunStore load(Path file, String scenario) {
        InMemoryRunStore store = new InMemoryRunStore();
        try {
            for (Map.Entry<String, JsonNode> journal
                    : Http.JSON.readTree(file.toFile()).path(scenario).properties()) {
                List<JournalEntry> entries = new ArrayList<>();
                for (JsonNode entry : journal.getValue()) {
                    entries.add(new JournalEntry(entries.size(),
                            Instant.parse(entry.path("at").asText()),
                            entry.path("formatVersion").asInt(), entry.path("type").asText(),
                            entry.path("dataJson").asText()));
                }
                store.append(new RunId(journal.getKey()), 0, entries);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return store;
    }

    /** Saves nothing more after an entry of one type, as if the process had ended. */
    static final class StoppingStore implements RunStore {

        private final InMemoryRunStore inner = new InMemoryRunStore();
        private final Set<String> ids = new ConcurrentSkipListSet<>();
        private final String lastType;
        private boolean stopped;

        StoppingStore(String lastType) {
            this.lastType = lastType;
        }

        @Override
        public synchronized void append(
                RunId run, long expectedSequence, List<JournalEntry> entries) {
            if (stopped) {
                throw new IllegalStateException("Stopped on purpose");
            }
            inner.append(run, expectedSequence, entries);
            ids.add(run.value());
            if (entries.stream().anyMatch(entry -> entry.type().equals(lastType))) {
                stopped = true;
                throw new IllegalStateException("Stopped on purpose");
            }
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        synchronized JsonNode save() {
            ObjectNode journals = Http.JSON.createObjectNode();
            for (String id : ids) {
                ArrayNode entries = journals.putArray(id);
                for (JournalEntry entry : inner.read(new RunId(id))) {
                    entries.addObject()
                            .put("at", entry.at().toString())
                            .put("formatVersion", entry.formatVersion())
                            .put("type", entry.type())
                            .put("dataJson", entry.dataJson());
                }
            }
            return journals;
        }
    }
}
