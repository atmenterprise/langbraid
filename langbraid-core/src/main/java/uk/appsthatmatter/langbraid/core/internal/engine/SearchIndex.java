// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds tools and skills by words. The same query always finds the same, so a search that is
 * repeated after a crash changes nothing.
 */
final class SearchIndex {

    private static final Pattern BETWEEN_WORDS =
            Pattern.compile("[^\\p{L}\\p{N}]+|(?<=\\p{Ll})(?=\\p{Lu})"
                    + "|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
    /** How much more a word in a name says than one in a description. */
    private static final double NAME_WEIGHT = 3;
    /** How much a word with another ending counts, such as the plural. */
    private static final double SIMILAR = 0.5;
    private static final int MIN_SIMILAR_LENGTH = 3;

    private SearchIndex() {}

    /** Something that can be found. */
    record Entry(String name, String description, boolean isSkill) {}

    private record Indexed(Entry entry, Set<String> name, Set<String> description) {

        double match(String word) {
            return Math.max(NAME_WEIGHT * best(word, name), best(word, description));
        }

        private static double best(String word, Set<String> words) {
            return words.contains(word) ? 1
                    : words.stream().anyMatch(other -> isSimilar(word, other)) ? SIMILAR : 0;
        }
    }

    private record Scored(Indexed found, double score) {}

    /** The entries that match any word of the query, best first. Rare words count for more. */
    static List<Entry> find(String query, List<Entry> entries, int maxResults) {
        List<Indexed> index = entries.stream().map(entry -> new Indexed(
                entry, words(entry.name()), words(entry.description()))).toList();
        double[] scores = new double[index.size()];
        for (String word : words(query)) {
            double[] matches = index.stream().mapToDouble(each -> each.match(word)).toArray();
            long matching = index.stream().filter(each -> each.match(word) > 0).count();
            for (int i = 0; i < scores.length; i++) {
                scores[i] += matches[i]
                        * Math.log(1 + (double) scores.length / Math.max(1, matching));
            }
        }
        List<Scored> found = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            if (scores[i] > 0) {
                found.add(new Scored(index.get(i), scores[i]));
            }
        }
        // Sorting keeps the order of the agent's tools where nothing else decides.
        return found.stream()
                .sorted(Comparator.comparingDouble(Scored::score).reversed()
                        .thenComparingInt(each -> each.found().name().size()))
                .limit(maxResults).map(each -> each.found().entry()).toList();
    }

    private static Set<String> words(String text) {
        Set<String> words = new LinkedHashSet<>();
        for (String word : BETWEEN_WORDS.split(text)) {
            if (!word.isEmpty()) {
                words.add(word.toLowerCase(Locale.ROOT));
            }
        }
        return words;
    }

    private static boolean isSimilar(String one, String other) {
        if (stem(one).equals(stem(other))) {
            return true;
        }
        String shorter = one.length() < other.length() ? one : other;
        String longer = shorter.equals(one) ? other : one;
        return shorter.length() >= MIN_SIMILAR_LENGTH
                && shorter.length() * 2 >= longer.length() && longer.startsWith(shorter);
    }

    /** Without the usual English endings, such as those of companies or creating. */
    private static String stem(String word) {
        String stem = word;
        if (stem.length() > 4 && stem.endsWith("ies")) {
            return stem.substring(0, stem.length() - 3) + "y";
        }
        if (stem.length() > 5 && stem.endsWith("ing")) {
            stem = stem.substring(0, stem.length() - 3);
        } else if (stem.length() > 3 && stem.endsWith("s") && !stem.endsWith("ss")) {
            stem = stem.substring(0, stem.length() - 1);
        }
        return stem.length() > 3 && stem.endsWith("e")
                ? stem.substring(0, stem.length() - 1) : stem;
    }
}
