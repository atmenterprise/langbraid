// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Times an append of one entry to runs that already have many. */
final class AppendBenchmark {

    private static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final String DATA = "{\"text\":\"" + "x".repeat(500) + "\"}";

    private AppendBenchmark() {}

    static Table measure(Stores stores, Settings settings) {
        int appends = settings.appends().total() * stores.appendsPerSample();
        List<Journals> cases = settings.journalSizes().stream()
                .map(size -> new Journals(stores.create(), size, appends))
                .toList();
        stores.settle();
        List<Samples> samples = Rounds.measure(settings.appends(), cases,
                journals -> journals.append(stores.appendsPerSample()));
        return Table.of("Append one entry, " + stores.name() + " (microseconds)",
                "Entries already in the run", settings.journalSizes(), samples, 1_000);
    }

    /**
     * Enough runs of one size that the measured appends make none of them more than 1% longer,
     * or one entry longer if that is more.
     */
    private static final class Journals {

        private final RunStore store;
        private final int size;
        private final List<RunId> runs;
        private int appended;

        Journals(RunStore store, int size, int appends) {
            this.store = store;
            this.size = size;
            int growth = Math.max(1, size / 100);
            this.runs = Stream.generate(RunId::random)
                    .limit(Math.ceilDiv(appends, growth))
                    .toList();
            if (size > 0) {
                List<JournalEntry> entries =
                        IntStream.range(0, size).mapToObj(AppendBenchmark::entry).toList();
                runs.forEach(run -> fill(run, entries));
            }
        }

        /**
         * Writes the last entry on its own. A list filled in one go has no spare room, so the
         * first measured append in memory would otherwise include copying the whole list.
         */
        private void fill(RunId run, List<JournalEntry> entries) {
            int last = entries.size() - 1;
            store.append(run, 0, entries.subList(0, last));
            store.append(run, last, entries.subList(last, last + 1));
        }

        /** Appends to one run after another, and returns the nanoseconds that each took. */
        double append(int count) {
            List<Append> next = IntStream.range(appended, appended + count)
                    .mapToObj(i -> {
                        int sequence = size + i / runs.size();
                        return new Append(
                                runs.get(i % runs.size()), sequence, List.of(entry(sequence)));
                    })
                    .toList();
            appended += count;
            long start = System.nanoTime();
            for (Append append : next) {
                store.append(append.run(), append.sequence(), append.entries());
            }
            return (System.nanoTime() - start) / (double) count;
        }
    }

    private record Append(RunId run, long sequence, List<JournalEntry> entries) {}

    private static JournalEntry entry(int sequence) {
        return new JournalEntry(sequence, AT, 1, "bench", DATA);
    }
}
