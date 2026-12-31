// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.bench.Benchmarks.Benchmark;

/** Checks that every benchmark still runs. It says nothing about speed. */
class BenchmarksTest {

    @Test
    void runsInMemory() {
        check(new MemoryStores());
    }

    @Test
    void runsOnPostgres() {
        assumeTrue(PostgresStores.isAvailable(), "Docker is not running");
        try (PostgresStores stores = PostgresStores.start()) {
            check(stores);
        }
    }

    private static void check(Stores stores) {
        for (Benchmark benchmark : Benchmark.values()) {
            Table table = benchmark.measure(stores, Settings.quick());
            assertEquals(benchmark == Benchmark.LARGE_RESULT ? 1 : 2, table.rows().size());
            for (List<String> row : table.rows()) {
                assertEquals(table.columns().size(), row.size());
                assertTrue(Double.parseDouble(row.get(1)) > 0, table::markdown);
            }
        }
    }
}
