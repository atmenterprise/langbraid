// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Writes {@link StoredServerRuns} with the version it is compiled against. */
class StoredRunsWriterTest {

    private static final String WRITE = "langbraid.stored-runs.write";

    @Test
    @EnabledIfSystemProperty(named = WRITE, matches = ".+")
    void writesTheJournals() {
        StoredServerRuns.write(Path.of(System.getProperty(WRITE)));
    }
}
