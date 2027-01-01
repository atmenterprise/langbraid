// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Checks that a run which uses nothing new is stored exactly as 0.1.1 stored it, so that 0.1.1 can
 * still continue it while an application is being upgraded, or after going back.
 */
class StoredRunsWriterTest {

    private static final String WRITE = "langbraid.stored-runs.write";

    /** Its branches run at the same time, so their entries have no fixed order. */
    private static final String UNORDERED = "graph-paused-in-branch";

    static List<String> scenarios() {
        return StoredRuns.names().stream().filter(name -> !name.equals(UNORDERED)).toList();
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    @DisabledIfSystemProperty(named = WRITE, matches = ".+")
    void writesWhatV011Wrote(String scenario) {
        assertEquals(comparable(StoredRunsFile.read().journals(scenario)),
                comparable(StoredRuns.journals(
                        scenario, StoredRuns.SCENARIOS.get(scenario))));
    }

    /** For {@code compat/run-rolling.sh}: saves what the version in use writes. */
    @Test
    @EnabledIfSystemProperty(named = WRITE, matches = ".+")
    void writesTheJournals() {
        StoredRunsFile.write(Path.of(System.getProperty(WRITE)), StoredRuns.SCENARIOS);
    }

    /** Everything but the times and the random IDs of nested runs, one entry on each line. */
    private static String comparable(Map<RunId, List<JournalEntry>> journals) {
        List<String> lines = new ArrayList<>();
        journals.forEach((run, entries) -> {
            lines.add(run.value());
            entries.forEach(entry -> lines.add(entry.sequence() + " " + entry.type() + " "
                    + entry.formatVersion() + " " + entry.dataJson()));
        });
        String text = String.join("\n", lines);
        int number = 0;
        for (RunId run : journals.keySet()) {
            text = text.replace(run.value(), "run" + number++);
        }
        return text;
    }
}
