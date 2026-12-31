# Baseline for 0.1.1

Measured before any engine or store change of 0.1.2, on commit `7a4088c`, whose library code is the same as 0.1.1.

**The machine was busy.** Other builds and containers ran throughout, and the load average rose from 11 to 34 on 8 logical processors. Compare medians, and expect absolute times to be better on a quiet machine. The later tables were measured under the higher load.

- Machine: laptop, Intel Core i5-8259U at 2.30 GHz, 16 GB of memory. Docker had 8 processors and 7.7 GB.
- Command:
  ```sh
  mvn -B -ntp -q -P bench -pl langbraid-bench -am verify -DskipTests
  ```
- Date: 2026-12-31
- Java: 21.0.13.1+2-LTS, OpenJDK 64-Bit Server VM
- System: Mac OS X 15.8.5, x86_64, 8 logical processors
- Maximum heap: 2048 MB
- PostgreSQL: postgres:17-alpine in Docker
- Load average at the start: 11.1

### Append one entry, in memory (microseconds)

| Entries already in the run | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 0 | 0.32 | 0.26 | 0.39 | 1000 |
| 100 | 0.29 | 0.24 | 0.53 | 1000 |
| 1000 | 0.32 | 0.26 | 0.44 | 1000 |
| 10000 | 0.30 | 0.25 | 0.37 | 1000 |

### Resume a paused run, in memory (milliseconds)

| Model calls before the pause | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 10 | 1.24 | 0.90 | 3.05 | 60 |
| 100 | 4.21 | 2.85 | 8.37 | 60 |
| 500 | 18.1 | 12.2 | 32.3 | 60 |

### Run with a large tool result, in memory (milliseconds)

| Tool result (bytes) | Median | 10th percentile | 90th percentile | Samples | Journal (bytes) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 5242880 | 22.0 | 19.0 | 33.6 | 30 | 10488149 |

### Many runs at once, in memory (completed runs per second)

| Runs at once | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 1047.1 | 584.2 | 1329.6 | 10 |
| 50 | 7776.0 | 3991.0 | 12224.0 | 10 |
| 500 | 7739.1 | 4795.0 | 8817.4 | 10 |

### Append one entry, PostgreSQL (microseconds)

| Entries already in the run | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 0 | 2980.6 | 2333.5 | 4655.8 | 1000 |
| 100 | 3043.0 | 2431.0 | 4474.4 | 1000 |
| 1000 | 3231.0 | 2622.8 | 4859.8 | 1000 |
| 10000 | 5329.8 | 4531.9 | 6984.8 | 1000 |

### Resume a paused run, PostgreSQL (milliseconds)

| Model calls before the pause | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 10 | 23.5 | 21.4 | 28.0 | 60 |
| 100 | 29.7 | 26.9 | 42.0 | 60 |
| 500 | 59.1 | 51.2 | 66.3 | 60 |

### Run with a large tool result, PostgreSQL (milliseconds)

| Tool result (bytes) | Median | 10th percentile | 90th percentile | Samples | Journal (bytes) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 5242880 | 474.6 | 380.4 | 702.1 | 30 | 10488149 |

### Many runs at once, PostgreSQL (completed runs per second)

| Runs at once | Median | 10th percentile | 90th percentile | Samples |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 10.4 | 9.60 | 11.9 | 10 |
| 50 | 55.1 | 49.7 | 61.0 | 10 |
| 500 | 53.9 | 49.0 | 60.1 | 10 |

Load average at the end: 34.1

## What it shows

- In memory, an append costs the same at every size. On PostgreSQL, an append to a run with 10,000 entries takes 1.8 times as long as to a new run, even straight after a vacuum. The store counts the run's rows before each append.
- Resuming after 500 model calls takes 15 times as long as after 10 in memory, and 2.5 times on PostgreSQL.
- A 5 MB (5,242,880 byte) tool result is written to the journal twice.
- On PostgreSQL, 500 runs at once complete no more per second than 50. Both use the same pool of 16 connections.
