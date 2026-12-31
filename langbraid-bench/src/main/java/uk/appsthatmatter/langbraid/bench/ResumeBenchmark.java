// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/**
 * Times the resume of a run that paused for approval at its last tool call. A resume reads the
 * journal, runs the approved tool, calls the model once more and finishes the run.
 */
final class ResumeBenchmark {

    private static final String RESULT = "x".repeat(500);

    private ResumeBenchmark() {}

    static Table measure(Stores stores, Settings settings) {
        RunStore store = stores.create();
        List<PausedRuns> cases = settings.modelCalls().stream()
                .map(calls -> PausedRuns.create(store, calls, settings.resumes().total()))
                .toList();
        stores.settle();
        List<Samples> samples = Rounds.measure(settings.resumes(), cases, PausedRuns::resumeNext);
        return Table.of("Resume a paused run, " + stores.name() + " (milliseconds)",
                "Model calls before the pause", settings.modelCalls(), samples, 1_000_000);
    }

    /** Copies of one paused run. Each can be resumed only once. */
    private record PausedRuns(Agent<String> agent, Deque<RunId> runs, List<Decision> decisions) {

        static PausedRuns create(RunStore store, int modelCalls, int copies) {
            List<String> toolCalls =
                    new ArrayList<>(Collections.nCopies(modelCalls - 1, BenchAgent.LOOKUP));
            toolCalls.add(BenchAgent.PUBLISH);

            RunStore first = new InMemoryRunStore();
            RunResult<String> result = BenchAgent.create(first, toolCalls, RESULT).run("Start");
            if (!(result instanceof RunResult.AwaitingDecision<String> paused)) {
                throw new IllegalStateException("The run did not pause: " + result);
            }
            List<JournalEntry> journal = first.read(paused.run());
            Deque<RunId> runs = new ArrayDeque<>();
            for (int i = 0; i < copies; i++) {
                RunId copy = RunId.random();
                store.append(copy, 0, journal);
                runs.add(copy);
            }
            List<Decision> decisions = paused.pending().stream()
                    .map(PausedRuns::approve)
                    .toList();
            return new PausedRuns(
                    BenchAgent.create(store, toolCalls, RESULT), runs, decisions);
        }

        double resumeNext() {
            RunId run = runs.remove();
            long start = System.nanoTime();
            RunResult<String> result = agent.resume(run, decisions);
            long nanos = System.nanoTime() - start;
            BenchAgent.checkCompleted(result);
            return nanos;
        }

        private static Decision approve(PendingDecision pending) {
            return pending.approve("bench");
        }
    }
}
