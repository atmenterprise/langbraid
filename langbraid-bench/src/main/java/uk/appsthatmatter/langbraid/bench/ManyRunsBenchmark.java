// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.run.RunResult;

/** Measures how many short runs one store completes per second, with many in progress. */
final class ManyRunsBenchmark {

    /** Each run makes this many model calls, and a tool call between each two. */
    private static final int MODEL_CALLS = 5;
    /** Each thread makes this many runs, so that most of the time every thread is busy. */
    private static final int RUNS_PER_THREAD = 4;
    /** With few threads, they make more runs, so that a sample isn't too short. */
    private static final int MIN_RUNS = 50;

    private ManyRunsBenchmark() {}

    static Table measure(Stores stores, Settings settings) {
        List<Samples> samples = Rounds.measure(settings.manyRuns(), settings.concurrentRuns(),
                atOnce -> runsPerSecond(stores, atOnce));
        return Table.of("Many runs at once, " + stores.name() + " (completed runs per second)",
                "Runs at once", settings.concurrentRuns(), samples, 1);
    }

    private static double runsPerSecond(Stores stores, int atOnce) {
        int runs = Math.max(atOnce * RUNS_PER_THREAD, MIN_RUNS);
        Agent<String> agent = BenchAgent.create(stores.create(),
                Collections.nCopies(MODEL_CALLS - 1, BenchAgent.LOOKUP), "Found it");
        try (ThreadPoolExecutor threads = new ThreadPoolExecutor(
                atOnce, atOnce, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>())) {
            threads.prestartAllCoreThreads();
            List<Future<RunResult<String>>> results = new ArrayList<>();
            long start = System.nanoTime();
            for (int i = 0; i < runs; i++) {
                results.add(threads.submit(() -> agent.run("Start")));
            }
            for (Future<RunResult<String>> result : results) {
                BenchAgent.checkCompleted(result.get());
            }
            return runs / ((System.nanoTime() - start) / 1e9);
        } catch (ExecutionException e) {
            throw new IllegalStateException("A run failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }
}
