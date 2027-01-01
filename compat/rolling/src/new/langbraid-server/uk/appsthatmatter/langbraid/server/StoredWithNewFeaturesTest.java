// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** Writes what this version's server stores, for 0.1.1. {@code run-rolling.sh} runs it. */
class StoredWithNewFeaturesTest {

    private static final Path FILE = Path.of(System.getProperty("langbraid.stored-runs.write"));

    @Test
    void writesTheJournals() throws IOException {
        StoredServerRuns.write(FILE);
        ObjectNode all = (ObjectNode) Http.JSON.readTree(FILE.toFile());
        all.set("deleted", deleted());
        all.set("only-the-key-of-an-agent", onlyTheKeyOfAnAgent());
        StoredServerRuns.save(FILE, all);
    }

    /** What is left of the completed run once it was deleted. */
    private static JsonNode deleted() {
        InMemoryRunStore store = StoredServerRuns.load(FILE, "completed");
        try (LangbraidServer server = StoredServerRuns.serve(new Orders(store, 0), store)) {
            String run = new Http(server.uri(), "alice-token").post("/v1/runs",
                    StoredServerRuns.ORDER, "Idempotency-Key", StoredServerRuns.KEY)
                    .json().path("id").asText();
            server.retention().deleteRun(new RunId(run));
        }
        StoredServerRuns.StoppingStore left = new StoredServerRuns.StoppingStore(null);
        for (JournalEnd end : store.listByLastEntry(
                "server_run_deleted", Instant.MAX, null, 10)) {
            for (JournalEntry entry : store.read(end.run())) {
                left.append(end.run(), entry.sequence(), List.of(entry));
            }
        }
        return left.save();
    }

    private static JsonNode onlyTheKeyOfAnAgent() {
        StoredServerRuns.StoppingStore store =
                new StoredServerRuns.StoppingStore("server_idempotency_key");
        Agent<String> helper = Agent.builder("helper").model(ScriptedModel.of()).store(store)
                .build();
        try (LangbraidServer server = LangbraidServer.builder().agent(helper)
                .authenticator(StoredServerRuns.USERS).store(store).bind("127.0.0.1", 0).start()) {
            new Http(server.uri(), "alice-token").post("/v1/runs",
                    "{\"target\":\"helper\",\"input\":\"Order tea\"}",
                    "Idempotency-Key", StoredServerRuns.KEY);
        }
        return store.save();
    }
}
