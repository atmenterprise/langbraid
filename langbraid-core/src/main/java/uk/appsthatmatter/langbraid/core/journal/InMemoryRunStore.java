// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.journal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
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

    /** What {@code ConversationLog} writes when a turn is added. More follows once it started. */
    private static final String TURN = "conversation_turn";

    /** The oldest first. Run IDs only keep the order the same from page to page. */
    private static final Comparator<JournalEnd> OLDEST_FIRST = Comparator
            .comparing(JournalEnd::at).thenComparing(end -> end.run().value());

    private final int maxRuns;
    private final Map<RunId, List<JournalEntry>> runs = new LinkedHashMap<>();
    /**
     * The log of each conversation, by the runs of its turns, which are only forgotten together.
     */
    private final Map<RunId, RunId> turns = new HashMap<>();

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
            turnsIn(entries).forEach(turn -> turns.put(turn, run));
            moveToEnd(run);
        } else if (turns.containsKey(run)) {
            moveToEnd(turns.get(run));
        }
    }

    /** The oldest are looked at first, and this conversation is in use. */
    private void moveToEnd(RunId log) {
        List<JournalEntry> journal = runs.remove(log);
        if (journal != null) {
            runs.put(log, journal);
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

    @Override
    public synchronized boolean deleteIfLast(RunId run, JournalEntry last) {
        return RunStore.super.deleteIfLast(run, last);
    }

    @Override
    public synchronized List<JournalEnd> listByLastEntry(
            String type, Instant before, JournalEnd after, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        // The newest of those found so far is at the head, so that an older one can replace it.
        PriorityQueue<JournalEnd> oldest = new PriorityQueue<>(OLDEST_FIRST.reversed());
        runs.forEach((run, journal) -> {
            JournalEntry last = journal.getLast();
            if (!last.type().equals(type) || !last.at().isBefore(before)) {
                return;
            }
            JournalEnd end = new JournalEnd(run, last.at());
            if (after == null || OLDEST_FIRST.compare(end, after) > 0) {
                oldest.add(end);
                if (oldest.size() > limit) {
                    oldest.remove();
                }
            }
        });
        return oldest.stream().sorted(OLDEST_FIRST).toList();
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
            } else if (journal.getLast().endsRun() && !turns.containsKey(entry.getKey())) {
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
                ? !log.getLast().type().equals(TURN)
                : latest.getLast().endsRun();
    }

    private static List<RunId> turnsIn(List<JournalEntry> log) {
        return log.stream()
                .filter(entry -> entry.type().equals(TURN))
                .map(entry -> new RunId(Json.parse(entry.dataJson()).path("runId").asText()))
                .toList();
    }
}
