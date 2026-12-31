// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Keeps journals in memory. When there are too many, the oldest finished runs are forgotten.
 * Unfinished runs are always kept.
 *
 * <p>A conversation is kept or forgotten as a whole, with the runs of all its turns, and counts
 * as finished when its latest turn has. The conversation used least recently is forgotten first.
 * A turn for a forgotten conversation starts it again from nothing.
 */
public final class InMemoryRunStore implements RunStore {

    private static final int DEFAULT_MAX_RUNS = 1000;

    /** What {@code ConversationLog} writes when a turn is added, and once its run has started. */
    private static final String TURN = "conversation_turn";
    private static final String TURN_STARTED = "conversation_turn_started";

    private final int maxRuns;
    private final Map<RunId, List<JournalEntry>> runs = new LinkedHashMap<>();
    /** The runs of conversations' turns, which are only forgotten with the conversation. */
    private final Set<RunId> turns = new HashSet<>();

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
        List<JournalEntry> stored = runs.computeIfAbsent(run, id -> new ArrayList<>());
        stored.addAll(entries);
        if (isConversation(stored)) {
            turns.addAll(turnsIn(entries));
            // The oldest are looked at first, and this one is in use.
            runs.remove(run);
            runs.put(run, stored);
        }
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
        List<JournalEntry> deleted = runs.remove(run);
        if (deleted != null && isConversation(deleted)) {
            // Its runs are now like any other.
            turnsIn(deleted).forEach(turns::remove);
        }
    }

    private void forgetOldRuns() {
        List<RunId> oldest = new ArrayList<>();
        int left = runs.size();
        for (Map.Entry<RunId, List<JournalEntry>> entry : runs.entrySet()) {
            if (left < maxRuns) {
                break;
            }
            List<JournalEntry> journal = entry.getValue();
            if (isConversation(journal)) {
                if (isIdle(journal)) {
                    List<RunId> its = turnsIn(journal).stream().filter(runs::containsKey).toList();
                    oldest.addAll(its);
                    oldest.add(entry.getKey());
                    left -= its.size() + 1;
                }
            } else if (journal.getLast().endsRun() && !turns.contains(entry.getKey())) {
                oldest.add(entry.getKey());
                left--;
            }
        }
        for (RunId run : oldest) {
            runs.remove(run);
            turns.remove(run);
        }
    }

    private static boolean isConversation(List<JournalEntry> journal) {
        return journal.getFirst().type().equals(TURN);
    }

    /** Whether the conversation's latest turn has finished. */
    private boolean isIdle(List<JournalEntry> log) {
        List<JournalEntry> latest = runs.get(turnsIn(log).getLast());
        return latest == null
                // Its run was deleted, or else is about to start.
                ? log.getLast().type().equals(TURN_STARTED)
                : latest.getLast().endsRun();
    }

    private static List<RunId> turnsIn(List<JournalEntry> log) {
        return log.stream()
                .filter(entry -> entry.type().equals(TURN))
                .map(entry -> new RunId(Json.parse(entry.dataJson()).path("runId").asText()))
                .toList();
    }
}
