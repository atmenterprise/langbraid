// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import uk.appsthatmatter.langbraid.core.journal.RunStore;

/** Creates the stores that benchmarks write to. */
interface Stores {

    /** The kind of store, for the results. */
    String name();

    /** Creates an empty store that keeps every run. */
    RunStore create();

    /**
     * How many appends to time together. One append in memory is too short to time alone.
     */
    int appendsPerSample();

    /** Called after test data is written and before anything is timed. */
    void settle();
}
