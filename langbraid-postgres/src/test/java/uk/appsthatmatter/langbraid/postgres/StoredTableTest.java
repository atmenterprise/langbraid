// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/** Uses a table that another version created, without changing it. See {@link StoredTable}. */
class StoredTableTest {

    @Test
    void readsAndFinishesRunsInATableOfAnotherVersion() throws Exception {
        try (StoredTable table = StoredTable.create()) {
            List<String> definition = table.definition();
            PostgresRunStore store = new PostgresRunStore(table.dataSource, StoredTable.NAME);

            store.createTableIfMissing();

            assertEquals(definition, table.definition());
            table.journals.forEach((run, entries) -> assertEquals(entries, store.read(run)));
            Agent<String> filer = table.filer(store);
            RunResult<String> done = filer.resume(new RunId("paused"), approval(
                    filer.resume(new RunId("paused"))));
            assertEquals("Filed",
                    assertInstanceOf(RunResult.Completed.class, done).output());
            assertEquals(List.of("7"), table.saved);
            RunResult<String> added = filer.run("File item 7");
            assertEquals(7, store.read(added.run()).size());
        }
    }

    private static List<Decision> approval(RunResult<String> result) {
        if (result instanceof RunResult.AwaitingDecision<String> waiting) {
            return List.of(waiting.pending().getFirst().approve("ana"));
        }
        throw new AssertionError("Not paused: " + result);
    }
}
