// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.postgres;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.ds.PGSimpleDataSource;

/** Writes the SQL of {@link StoredTable} with the version it is compiled against. */
class StoredRunsWriterTest {

    private static final String WRITE = "langbraid.stored-runs.write";

    @Test
    @EnabledIfSystemProperty(named = WRITE, matches = ".+")
    void writesTheSql() throws IOException {
        Path file = Path.of(System.getProperty(WRITE));
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, new PostgresRunStore(new PGSimpleDataSource(), StoredTable.NAME)
                .createTableSql() + "\n");
    }
}
