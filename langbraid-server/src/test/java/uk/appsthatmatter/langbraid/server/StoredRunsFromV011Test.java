// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Runs that a 0.1.1 server stored, served and finished by this version. The journals are in
 * {@code compat/v0.1.1-server-runs.json}, made by {@link StoredServerRuns}.
 */
class StoredRunsFromV011Test {

    private InMemoryRunStore store;
    private Orders orders;
    private LangbraidServer server;
    private Http alice;

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void finishesARunThatWaitsForADecision() {
        load("awaiting-decision");

        String run = retry().path("id").asText();
        Http.Response other = alice.post("/v1/runs",
                StoredServerRuns.ORDER.replace("tea", "coffee"),
                "Idempotency-Key", StoredServerRuns.KEY);
        assertEquals(422, other.status(), other.body());
        assertEquals(404, new Http(server.uri(), "bob-token").get("/v1/runs/" + run).status());
        List<Http.Event> before = alice.events(run, null);
        assertEquals("awaiting_decision", before.getLast().data().path("status").asText());

        JsonNode done = approve(run);

        assertEquals("[\"checked\",\"sent\"]", done.at("/output/value/notes").toString());
        assertEquals(1, orders.sent.get());
        assertEquals(0, orders.started(), "0.1.1 had the draft");
        List<Http.Event> events = alice.events(run, null);
        assertEquals(before.subList(0, before.size() - 1),
                events.subList(0, before.size() - 1), "the same events, with the same IDs");
        JsonNode record = alice.get("/v1/runs/" + run + "/record").json();
        assertTrue(record.toString().contains("\"decidedBy\":\"alice\""));
        assertFalse(record.path("run").has("user"), "0.1.1 didn't say who the run was for");
    }

    @Test
    void resumesARunThatStoppedWithTheServer() {
        load("interrupted");
        String run = retry().path("id").asText();
        assertEquals("interrupted", alice.get("/v1/runs/" + run).json().path("status").asText());

        assertEquals(202, alice.post("/v1/runs/" + run + "/resume", "").status());

        StoredServerRuns.awaitStatus(alice, run, "awaiting_decision");
        approve(run);
        assertEquals(1, orders.sent.get());
        assertEquals(0, orders.started());
    }

    /**
     * The 0.1.1 server stopped between using the key and accepting the run. This looks the same as
     * a deleted run whose key was left, so the key is refused rather than running anything twice.
     */
    @Test
    void refusesAKeyWhoseRunWasNeverAccepted() {
        load("only-the-key");

        Http.Response retried = alice.post("/v1/runs", StoredServerRuns.ORDER,
                "Idempotency-Key", StoredServerRuns.KEY);

        assertEquals(410, retried.status(), retried.body());
        assertEquals("run_deleted", retried.json().path("error").asText());
        assertEquals(0, orders.started());
    }

    @Test
    void deletesAFinishedRunAndEverythingAboutIt() {
        load("completed");
        String run = retry().path("id").asText();
        assertEquals("completed", alice.get("/v1/runs/" + run).json().path("status").asText());

        assertEquals(new RetentionReport(2, 0, Map.of()),
                server.retention().deleteRun(new RunId(run)), "with the draft's run");

        assertEquals(404, alice.get("/v1/runs/" + run).status());
        assertEquals(410, alice.post("/v1/runs", StoredServerRuns.ORDER,
                "Idempotency-Key", StoredServerRuns.KEY).status(), "nothing starts again");
        assertEquals(0, orders.started());
        for (String type : List.of("run_finished", "server_event", "server_idempotency_key",
                "server_run_deleted")) {
            for (JournalEnd left : store.listByLastEntry(type, Instant.MAX, null, 100)) {
                for (JournalEntry entry : store.read(left.run())) {
                    assertFalse(entry.dataJson().contains("tea"), left + " " + entry);
                }
            }
        }
    }

    /**
     * A 0.1.1 server would start a run from a key without its input. It refuses a key that doesn't
     * have the hash of the request.
     */
    @Test
    void writesKeysThatA011ServerRefuses() {
        serve(new InMemoryRunStore());
        assertEquals(201, alice.post("/v1/runs", StoredServerRuns.ORDER,
                "Idempotency-Key", StoredServerRuns.KEY).status());

        JournalEnd key = store.listByLastEntry(
                "server_idempotency_key", Instant.MAX, null, 10).getFirst();
        String data = store.read(key.run()).getFirst().dataJson();

        assertFalse(data.contains("\"input\"") || data.contains("\"requestHash\""), data);
        retry();
    }

    private void load(String scenario) {
        serve(StoredServerRuns.load(StoredServerRuns.FROM_V011, scenario));
    }

    private void serve(InMemoryRunStore stored) {
        store = stored;
        orders = new Orders(store, 0);
        server = StoredServerRuns.serve(orders, store);
        alice = new Http(server.uri(), "alice-token");
    }

    /** Sends the request that started the run again, with its key. */
    private JsonNode retry() {
        Http.Response retried = alice.post("/v1/runs", StoredServerRuns.ORDER,
                "Idempotency-Key", StoredServerRuns.KEY);
        assertEquals(200, retried.status(), retried.body());
        return retried.json();
    }

    private JsonNode approve(String run) {
        JsonNode waiting = alice.get("/v1/runs/" + run).json();
        assertEquals(202, alice.post("/v1/runs/" + run + "/decisions",
                StoredServerRuns.approval(waiting)).status());
        return StoredServerRuns.awaitStatus(alice, run, "completed");
    }
}
