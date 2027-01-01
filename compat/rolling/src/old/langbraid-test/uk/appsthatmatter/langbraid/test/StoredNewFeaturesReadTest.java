// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/**
 * Compiled against 0.1.1: which features of this version make a run that 0.1.1 can't read, and that
 * it then says so and changes nothing. {@code run-rolling.sh} runs it.
 */
class StoredNewFeaturesReadTest {

    /** What 0.1.1 can't read, by feature: the field or the type of entry that it doesn't know. */
    private static final Map<String, String> UNREADABLE = Map.ofEntries(
            Map.entry("user", "\"user\""),
            Map.entry("tenant", "\"tenant\""),
            Map.entry("graph-user", "\"user\""),
            Map.entry("conversation", "\"conversationId\""),
            Map.entry("resumed-with-a-changed-agent", "segment_started"),
            Map.entry("cached-tokens", "\"cacheReadInputTokens\""),
            Map.entry("cache-price", "\"cacheReadPerMillionTokens\""),
            Map.entry("context-window", "context_assembled"),
            Map.entry("context-budget", "context_assembled"),
            Map.entry("context-limit", "context_assembled"),
            Map.entry("content-store-unused", "context_assembled"),
            Map.entry("large-result", "context_assembled"),
            Map.entry("compaction", "context_assembled"),
            Map.entry("skill-loaded", "skill_loaded"),
            Map.entry("tools-found", "tools_selected"),
            Map.entry("tools-selected", "\"added\""));

    /** Runs that 0.1.1 finishes, with what its own tools then do. */
    private static final Map<String, List<String>> FINISHED = Map.of(
            "resumed-by-a-user", List.of(),
            "context-window-without-limit", List.of("saved 7"),
            "tool-policy", List.of("saved 7"),
            "model-limiter", List.of("saved 7"),
            "timed-out-side-effect", List.of("saved 3"),
            "unknown-outcome", List.of("saved 3"),
            "branch-limit", List.of("published tea"));

    /** Their agents have other instructions or tools for 0.1.1. */
    private static final Set<String> CHANGED = Set.of("skills-unused", "tool-search-unused");

    private final StoredRunsFile file = StoredRunsFile.read();
    private final InMemoryRunStore store = new InMemoryRunStore();
    private final StoredRuns runs = new StoredRuns(store);

    static Set<String> unreadable() {
        return UNREADABLE.keySet();
    }

    static Set<String> finished() {
        return FINISHED.keySet();
    }

    static Set<String> changed() {
        return CHANGED;
    }

    @Test
    void coversEveryFeature() {
        Set<String> covered = new TreeSet<>(UNREADABLE.keySet());
        covered.addAll(FINISHED.keySet());
        covered.addAll(CHANGED);
        assertEquals(covered, new TreeSet<>(file.scenarios()));
    }

    @ParameterizedTest
    @MethodSource("unreadable")
    void refusesARunItCannotRead(String feature) {
        RunId run = file.load(feature, store);
        List<JournalEntry> before = store.read(run);

        String exported = refusal(() -> runs.filer().runRecord(run));
        String resumed = refusal(() -> resume(feature, run, List.of()));

        assertTrue(exported.contains(UNREADABLE.get(feature)), exported);
        assertTrue(resumed.contains(UNREADABLE.get(feature)), resumed);
        assertEquals(before, store.read(run));
        assertEquals(List.of(), runs.effects);
    }

    private static String refusal(Runnable read) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, read::run);
        return e.getMessage() + " " + (e.getCause() == null ? "" : e.getCause().getMessage());
    }

    @ParameterizedTest
    @MethodSource("finished")
    void finishesARunItCanRead(String feature) {
        RunId run = file.load(feature, store);
        assertTrue(!runs.filer().runRecord(run).toJson().isEmpty());

        RunResult<?> result = resume(feature, run, List.of());
        if (result instanceof RunResult.AwaitingDecision<?>) {
            result = resume(feature, run, StoredRuns.approveAll(result));
        }

        assertInstanceOf(RunResult.Completed.class, result);
        assertEquals(FINISHED.get(feature), runs.effects);
    }

    @ParameterizedTest
    @MethodSource("changed")
    void readsARunThatDidNotUseTheFeatureButSaysTheAgentChanged(String feature) {
        RunId run = file.load(feature, store);
        assertTrue(!runs.filer().runRecord(run).toJson().isEmpty());
        List<Decision> approval = StoredRuns.approveAll(runs.filer().resume(run));
        assertThrows(ChangedAgentException.class, () -> runs.filer().resume(run, approval));
        assertEquals(List.of(), runs.effects);
    }

    private RunResult<?> resume(String feature, RunId run, List<Decision> decisions) {
        Function<List<Decision>, RunResult<?>> agent = switch (feature) {
            case "graph-user" -> made -> runs.approvedOrders().resume(run, made);
            case "branch-limit" -> made -> runs.branches().resume(run, made);
            case "timed-out-side-effect", "unknown-outcome" ->
                    made -> runs.writer().resume(run, made);
            case "large-result", "content-store-unused", "compaction" ->
                    made -> runs.reader(StoredRuns.lookupThenAnswer()).resume(run, made);
            default -> made -> runs.filer().resume(run, made);
        };
        return agent.apply(decisions);
    }
}
