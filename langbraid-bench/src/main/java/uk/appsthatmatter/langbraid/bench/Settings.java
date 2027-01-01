// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.List;

/**
 * How much to measure. Each benchmark first makes {@code warmups} measurements that it throws
 * away, for each size.
 *
 * @param journalSizes how many entries a run has before the measured append
 * @param modelCalls how many model calls a run has made before it resumes
 * @param resultBytes the size of the large tool result
 * @param concurrentRuns how many runs are in progress at once
 */
record Settings(
        List<Integer> journalSizes,
        Repeats appends,
        List<Integer> modelCalls,
        Repeats resumes,
        int resultBytes,
        Repeats largeResults,
        List<Integer> concurrentRuns,
        Repeats manyRuns) {

    record Repeats(int warmups, int samples) {

        int total() {
            return warmups + samples;
        }
    }

    static Settings full() {
        return new Settings(
                List.of(0, 100, 1_000, 10_000), new Repeats(200, 1_000),
                List.of(10, 100, 500), new Repeats(20, 60),
                5 * 1024 * 1024, new Repeats(10, 30),
                List.of(1, 50, 500), new Repeats(2, 10));
    }

    static Settings quick() {
        return new Settings(
                List.of(0, 200), new Repeats(1, 5),
                List.of(2, 5), new Repeats(1, 3),
                100_000, new Repeats(1, 3),
                List.of(1, 5), new Repeats(1, 2));
    }
}
