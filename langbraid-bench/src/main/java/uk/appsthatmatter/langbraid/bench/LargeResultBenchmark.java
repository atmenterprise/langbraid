// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/** Times a run whose only tool call returns a large text, and measures its journal. */
final class LargeResultBenchmark {

    private LargeResultBenchmark() {}

    static Table measure(Stores stores, Settings settings) {
        String content = text(settings.resultBytes());
        Samples journalBytes = new Samples();
        Samples nanos = Rounds.measure(settings.largeResults(), List.of(content), result -> {
            RunStore store = stores.create();
            long start = System.nanoTime();
            RunResult<String> run =
                    BenchAgent.create(store, List.of(BenchAgent.LOOKUP), result).run("Start");
            long elapsed = System.nanoTime() - start;
            BenchAgent.checkCompleted(run);
            journalBytes.add(store.read(run.run()).stream()
                    .mapToLong(entry -> bytes(entry.dataJson()))
                    .sum());
            return elapsed;
        }).getFirst();

        List<String> columns = new ArrayList<>(List.of("Tool result (bytes)"));
        columns.addAll(Samples.COLUMNS);
        columns.add("Journal (bytes)");
        List<String> row = new ArrayList<>(List.of(String.valueOf(settings.resultBytes())));
        row.addAll(nanos.cells(1_000_000));
        row.add(String.valueOf((long) journalBytes.percentile(50)));
        return new Table("Run with a large tool result, " + stores.name() + " (milliseconds)",
                columns, List.of(row));
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Random letters and digits: PostgreSQL compresses text, and would shrink a repeated one. */
    private static String text(int length) {
        return new Random(1).ints(length, 0, 36)
                .map(digit -> Character.forDigit(digit, 36))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }
}
