// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * What only this version does, in a table that 0.1.1 created: first as it is, then with the index
 * that the application can add.
 */
class StoredRunsFromV011Test {

    @Test
    void findsAndDeletesRunsWithAndWithoutTheIndex() throws Exception {
        try (StoredTable table = StoredTable.create()) {
            PostgresRunStore store = new PostgresRunStore(table.dataSource, StoredTable.NAME);
            RunId completed = new RunId("completed");
            List<JournalEntry> entries = table.journals.get(completed);
            assertTrue(store.exists(completed));
            assertEquals(entries.subList(entries.size() - 1, entries.size()),
                    store.readFromLast(completed, "run_finished"));
            List<JournalEnd> without = finished(store);
            assertEquals(new TreeSet<>(table.journals.entrySet().stream()
                            .filter(run -> run.getValue().getLast().type().equals("run_finished"))
                            .map(run -> run.getKey().value()).toList()),
                    new TreeSet<>(without.stream().map(end -> end.run().value()).toList()));

            try (Connection connection = table.dataSource.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute(store.createIndexSql());
            }

            assertEquals(without, finished(store));
            assertEquals(1, new Retention(store).deleteRun(completed).runs());
            assertFalse(store.exists(completed));
            assertEquals(without.size() - 1, finished(store).size());
        }
    }

    private static List<JournalEnd> finished(PostgresRunStore store) {
        return store.listByLastEntry("run_finished", Instant.now(), null, 100);
    }
}
