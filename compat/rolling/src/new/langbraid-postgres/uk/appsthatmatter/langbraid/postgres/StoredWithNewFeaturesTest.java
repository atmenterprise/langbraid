// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** Writes the SQL for a table as this version creates it, with the index that 0.1.1 didn't have. */
class StoredWithNewFeaturesTest {

    @Test
    void writesTheSql() throws IOException {
        PostgresRunStore store =
                new PostgresRunStore(new PGSimpleDataSource(), StoredTable.NAME);
        Path file = Path.of(System.getProperty("langbraid.stored-runs.write"));
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, store.createTableSql() + ";\n" + store.createIndexSql() + "\n");
    }
}
