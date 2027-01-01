# Benchmarks

Measures the parts of LangBraid that slow down as runs grow. Never published, and a normal build only compiles it and runs one quick check.

| Name | Measures |
| --- | --- |
| `append` | Appending one entry to a run that already has 0, 100, 1,000 or 10,000 |
| `resume` | Resuming a run that paused after 10, 100 or 500 model calls, until it finishes |
| `large-result` | A run whose tool returns 5 MB: its time and the size of its journal |
| `many-runs` | Short runs completed per second, with 1, 50 or 500 at once on one store |

Each one runs in memory, then on PostgreSQL in Docker. Without Docker, the PostgreSQL part is skipped and says so. The model is scripted, so nothing calls a provider.

## Running them

From the repository root, with `JAVA_HOME` set to the Java version to measure:

```sh
mvn -q -P bench -pl langbraid-bench -am verify -DskipTests
```

This took 11 minutes for the baseline, and prints Markdown tables. To run only some, or to check quickly that everything works:

```sh
mvn -q -P bench -pl langbraid-bench -am verify -DskipTests -Dbench.args="append resume"
mvn -q -P bench -pl langbraid-bench -am verify -DskipTests -Dbench.args="quick"
```

## Reading the results

- This is a small harness of our own, not JMH: most of what it measures takes milliseconds and needs data written first. Don't read much into differences of a few microseconds.
- It reports medians with the 10th and 90th percentiles. Each round measures every size once, so other work on the machine affects all sizes about equally. If the 10th to 90th percentile ranges of two results overlap a lot, treat them as the same.
- Compare results only from the same machine and Java version, and preferably run both versions one after the other.
- Before timing appends and resumes on PostgreSQL, it runs `vacuum analyze`, which makes counting rows cheaper than on a table that was just written.
- Connections come from a pool of 16, so `many-runs` with more runs than that also measures waiting for a connection.
- PostgreSQL's times include its commits to Docker's disk, which can be much slower on a laptop than on a server.
- Journal bytes are the entries' JSON in UTF-8, before any compression by PostgreSQL.

The benchmarks use only the public API of 0.1.1, so the same source can measure older and newer versions.

## Recorded results

- [Baseline for 0.1.1](results/baseline-0.1.1.md)
- [0.1.2 compared with 0.1.1](results/0.1.2.md)
