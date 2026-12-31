// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.List;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;
import uk.appsthatmatter.langbraid.bench.Settings.Repeats;

/** Repeats measurements. */
final class Rounds {

    private Rounds() {}

    /**
     * Measures every case once in each round, starting with a different case each time. Other
     * work on the machine then slows every case about equally, instead of only one of them.
     *
     * @param measure makes one measurement of a case
     * @return the samples of each case, in the order of {@code cases}, without the warm-ups
     */
    static <C> List<Samples> measure(
            Repeats repeats, List<C> cases, ToDoubleFunction<C> measure) {
        List<Samples> samples = Stream.generate(Samples::new).limit(cases.size()).toList();
        for (int round = 0; round < repeats.total(); round++) {
            for (int i = 0; i < cases.size(); i++) {
                int index = (round + i) % cases.size();
                double value = measure.applyAsDouble(cases.get(index));
                if (round >= repeats.warmups()) {
                    samples.get(index).add(value);
                }
            }
        }
        return samples;
    }
}
