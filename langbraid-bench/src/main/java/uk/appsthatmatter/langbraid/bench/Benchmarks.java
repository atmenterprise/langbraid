// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.lang.management.ManagementFactory;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Runs the benchmarks and prints their results as Markdown. Takes the names of the benchmarks to
 * run, or {@code all}. {@code quick} makes only a few small measurements, to check that
 * everything works.
 */
public final class Benchmarks {

    /** Each benchmark, by its name on the command line. */
    enum Benchmark {
        APPEND(AppendBenchmark::measure),
        RESUME(ResumeBenchmark::measure),
        LARGE_RESULT(LargeResultBenchmark::measure),
        MANY_RUNS(ManyRunsBenchmark::measure);

        private final BiFunction<Stores, Settings, Table> measure;

        Benchmark(BiFunction<Stores, Settings, Table> measure) {
            this.measure = measure;
        }

        Table measure(Stores stores, Settings settings) {
            return measure.apply(stores, settings);
        }
    }

    private Benchmarks() {}

    public static void main(String[] args) {
        List<String> names = new ArrayList<>(
                Arrays.asList(String.join(" ", args).trim().split("\\s+")));
        Settings settings = names.remove("quick") ? Settings.quick() : Settings.full();
        Set<Benchmark> chosen = choose(names);

        printMachine();
        run(chosen, new MemoryStores(), settings);
        if (PostgresStores.isAvailable()) {
            try (PostgresStores postgres = PostgresStores.start()) {
                run(chosen, postgres, settings);
            }
        } else {
            System.out.println("PostgreSQL benchmarks SKIPPED: Docker is not running.\n");
        }
        System.out.println("Load average at the end: " + loadAverage());
    }

    private static Set<Benchmark> choose(List<String> names) {
        Set<Benchmark> chosen = new LinkedHashSet<>();
        for (String name : names) {
            if (name.isEmpty() || name.equals("all")) {
                chosen.addAll(List.of(Benchmark.values()));
            } else {
                chosen.add(Benchmark.valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_')));
            }
        }
        return chosen.isEmpty() ? new LinkedHashSet<>(List.of(Benchmark.values())) : chosen;
    }

    private static void run(Set<Benchmark> chosen, Stores stores, Settings settings) {
        for (Benchmark benchmark : chosen) {
            System.out.println(benchmark.measure(stores, settings).markdown());
        }
    }

    /** Leaves out anything that identifies the machine or its user. */
    private static void printMachine() {
        Runtime runtime = Runtime.getRuntime();
        System.out.println("- Date: " + LocalDate.now());
        System.out.println("- Java: " + Runtime.version() + ", " + System.getProperty("java.vm.name"));
        System.out.println("- System: " + System.getProperty("os.name") + " "
                + System.getProperty("os.version") + ", " + System.getProperty("os.arch") + ", "
                + runtime.availableProcessors() + " logical processors");
        System.out.println("- Maximum heap: " + runtime.maxMemory() / (1024 * 1024) + " MB");
        System.out.println("- PostgreSQL: " + PostgresStores.IMAGE + " in Docker");
        System.out.println("- Load average at the start: " + loadAverage() + "\n");
    }

    private static String loadAverage() {
        double load = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        return load < 0 ? "unknown" : String.format(Locale.ROOT, "%.1f", load);
    }
}
