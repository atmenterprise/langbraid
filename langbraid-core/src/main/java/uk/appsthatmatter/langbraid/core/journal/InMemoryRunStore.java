// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps journals in memory. When there are too many, the oldest finished runs are forgotten.
 * Unfinished runs are always kept.
 */
public final class InMemoryRunStore implements RunStore {

    private static final int DEFAULT_MAX_RUNS = 1000;

    private final int maxRuns;
    private final Map<RunId, List<JournalEntry>> runs = new LinkedHashMap<>();

    public InMemoryRunStore() {
        this(DEFAULT_MAX_RUNS);
    }

    public InMemoryRunStore(int maxRuns) {
        if (maxRuns < 1) {
            throw new IllegalArgumentException("maxRuns must be positive");
        }
        this.maxRuns = maxRuns;
    }

    @Override
    public synchronized void append(
            RunId run, long expectedSequence, List<JournalEntry> entries) {
        List<JournalEntry> journal = runs.getOrDefault(run, List.of());
        if (journal.size() != expectedSequence) {
            throw new ConflictException(run, expectedSequence, journal.size());
        }
        if (entries.isEmpty()) {
            return;
        }
        if (journal.isEmpty()) {
            forgetOldRuns();
        }
        runs.computeIfAbsent(run, id -> new ArrayList<>()).addAll(entries);
    }

    @Override
    public synchronized List<JournalEntry> read(RunId run) {
        return List.copyOf(runs.getOrDefault(run, List.of()));
    }

    @Override
    public synchronized boolean exists(RunId run) {
        return runs.containsKey(run);
    }

    @Override
    public synchronized List<JournalEntry> readFromLast(RunId run, String type) {
        List<JournalEntry> journal = runs.getOrDefault(run, List.of());
        for (int i = journal.size() - 1; i >= 0; i--) {
            if (journal.get(i).type().equals(type)) {
                return List.copyOf(journal.subList(i, journal.size()));
            }
        }
        return List.of();
    }

    @Override
    public synchronized void delete(RunId run) {
        runs.remove(run);
    }

    private void forgetOldRuns() {
        Iterator<List<JournalEntry>> oldest = runs.values().iterator();
        while (runs.size() >= maxRuns && oldest.hasNext()) {
            if (oldest.next().getLast().endsRun()) {
                oldest.remove();
            }
        }
    }
}
