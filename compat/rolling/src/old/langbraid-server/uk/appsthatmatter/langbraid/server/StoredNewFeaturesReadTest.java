// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * Compiled against 0.1.1: what its server does with the runs of this version's server in the same
 * store. It can't serve them, but must not run anything wrongly. {@code run-rolling.sh} runs it.
 */
class StoredNewFeaturesReadTest {

    private static final Path FILE = Path.of(System.getProperty("langbraid.stored-runs.read"));
    private static final String RUN_LOG = "langbraid-server/run/";

    private InMemoryRunStore store;
    private Orders orders;
    private final ScriptedModel model = ScriptedModel.of();

    /** Every run is made for its owner, whom 0.1.1 doesn't know. */
    @ParameterizedTest
    @ValueSource(strings = {"awaiting-decision", "completed", "interrupted"})
    void cannotServeItsRunsAndChangesNothing(String scenario) throws Exception {
        String run = null;
        for (Map.Entry<String, ?> journal
                : Http.JSON.readTree(FILE.toFile()).path(scenario).properties()) {
            if (journal.getKey().startsWith(RUN_LOG)) {
                run = journal.getKey().substring(RUN_LOG.length());
            }
        }
        try (LangbraidServer server = serve(scenario)) {
            Http alice = new Http(server.uri(), "alice-token");
            List<JournalEntry> before = store.read(new RunId(run));

            // Not an error, but not true either, which the upgrade guide warns about.
            assertEquals("interrupted",
                    alice.get("/v1/runs/" + run).json().path("status").asText());
            assertEquals(409, alice.get("/v1/runs/" + run + "/record").status());
            assertEquals(409, alice.post("/v1/runs/" + run + "/resume", "").status());
            assertEquals(422, retry(alice, StoredServerRuns.ORDER).status());

            assertEquals(before, store.read(new RunId(run)));
            assertEquals(0, orders.started());
            assertEquals(0, orders.sent.get());
        }
    }

    /** The key's entry has no input, so a run started from it would be wrong. */
    @Test
    void refusesAKeyWhoseRunHasNotStarted() {
        for (String scenario : List.of("only-the-key", "only-the-key-of-an-agent")) {
            try (LangbraidServer server = serve(scenario)) {
                Http.Response retried = retry(new Http(server.uri(), "alice-token"),
                        scenario.equals("only-the-key") ? StoredServerRuns.ORDER
                                : "{\"target\":\"helper\",\"input\":\"Order tea\"}");
                assertEquals(422, retried.status(), retried.body());
            }
            assertEquals(0, orders.started());
            assertTrue(model.requests().isEmpty());
        }
    }

    /** It doesn't know how the key of a deleted run is kept, so the same request runs again. */
    @Test
    void runsTheRequestOfADeletedRunAgain() {
        try (LangbraidServer server = serve("deleted")) {
            Http.Response retried =
                    retry(new Http(server.uri(), "alice-token"), StoredServerRuns.ORDER);
            assertEquals(201, retried.status(), retried.body());
        }
    }

    private LangbraidServer serve(String scenario) {
        store = StoredServerRuns.load(FILE, scenario);
        orders = new Orders(store, 0);
        Agent<String> helper = Agent.builder("helper").model(model).store(store).build();
        return LangbraidServer.builder().graph(orders.graph).agent(helper)
                .authenticator(StoredServerRuns.USERS).store(store).bind("127.0.0.1", 0).start();
    }

    private static Http.Response retry(Http alice, String body) {
        return alice.post("/v1/runs", body, "Idempotency-Key", StoredServerRuns.KEY);
    }
}
