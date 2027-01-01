// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.ArrayList;
import java.util.List;

/** One benchmark's results. */
record Table(String title, List<String> columns, List<List<String>> rows) {

    /** Creates a table with one row for each size, in the order of {@code sizes}. */
    static Table of(
            String title, String sizeColumn, List<Integer> sizes, List<Samples> samples, double unit) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < sizes.size(); i++) {
            rows.add(join(String.valueOf(sizes.get(i)), samples.get(i).cells(unit)));
        }
        return new Table(title, join(sizeColumn, Samples.COLUMNS), rows);
    }

    String markdown() {
        StringBuilder text = new StringBuilder("### ").append(title).append("\n\n");
        text.append(line(columns));
        text.append("|").append(" ---: |".repeat(columns.size())).append('\n');
        rows.forEach(row -> text.append(line(row)));
        return text.toString();
    }

    private static List<String> join(String first, List<String> rest) {
        List<String> all = new ArrayList<>(List.of(first));
        all.addAll(rest);
        return all;
    }

    private static String line(List<String> cells) {
        return "| " + String.join(" | ", cells) + " |\n";
    }
}
