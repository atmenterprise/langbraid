// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Measurements of one thing. Other work on the machine skews an average, so there is none. */
final class Samples {

    static final List<String> COLUMNS = List.of("Median", "10th percentile", "90th percentile", "Samples");

    private final List<Double> values = new ArrayList<>();

    void add(double value) {
        values.add(value);
    }

    /** The smallest value that at least this percentage of the samples don't exceed. */
    double percentile(int percent) {
        List<Double> sorted = values.stream().sorted().toList();
        int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** One value for each of {@link #COLUMNS}, with every value divided by {@code unit}. */
    List<String> cells(double unit) {
        return List.of(
                format(percentile(50) / unit),
                format(percentile(10) / unit),
                format(percentile(90) / unit),
                String.valueOf(values.size()));
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, value < 10 ? "%.2f" : "%.1f", value);
    }
}
