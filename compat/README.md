# Compatibility with earlier releases

These checks make sure that an application can upgrade without changing its code or its stored runs. Each needs the libraries of this checkout in the local Maven repository:

```sh
mvn install -DskipTests
sh compat/run-v0.1.0.sh
sh compat/run-v0.1.1.sh
sh compat/run-rolling.sh
```

To keep your own local repository as it is, set `MAVEN_ARGS=-Dmaven.repo.local=<directory>` for all four.

## Code: `run-v0.1.0.sh` and `run-v0.1.1.sh`

They take the examples and tests of a release from its tag and build them, unchanged, against the libraries of this checkout. Each release's tests use its own schemas, recordings and Python client, so the 0.1.1 Python client is also checked against this version's server.

- **0.1.0:** the examples and the tests of `langbraid-test`.
- **0.1.1:** the examples and the tests of every module but `langbraid-postgres`. Those are the run store contract, which is part of `langbraid-test`, so they would run this version's contract again, as the usual build does.

Some 0.1.1 tests skip themselves, as they do in the usual build: those that need a telemetry Collector, and the MCP tools in Go and Rust.

What is left out, because it was changed on purpose:

| Release | Test | Why |
|---|---|---|
| 0.1.0 | `ApprovalTest#checksApprovalSettings` | It expected that an agent that needs approval can't be used as a tool. Since 0.1.1 it can be one, and its pause pauses the calling run. |
| 0.1.1 | `ClaudeModelTest#reportsARefusal`, `ClaudeModelTest#ignoresWorkThatADeclinedModelDidBeforeAFallback` | They expected usage without cached tokens. Since 0.1.2 the usage also says how many input tokens were read from or written to a cache. The input tokens are the same. |
| 0.1.1 | `LangbraidServerTest#theOpenApiDescriptionCoversEveryRoute` | It lists every route of the server, and 0.1.2 added those for conversations. |
| 0.1.1 | `JournalCodecTest` | It creates journal events, which are internal and have new fields. The stored runs below check the format itself. |

The tests are named in `changed-since-v<release>.txt`, and `JournalCodecTest`, which doesn't compile, in `pom.xml`.

## Stored runs: the usual build

- `StoredRunsFromV010Test` and `StoredRunsFromV011Test` load journals that those releases wrote, and export, resume and finish them: runs that finished, reached a limit, wait for approval, or stopped during a tool or a model call, runs that called other agents, and graphs in each of these states. The server's `StoredRunsFromV011Test` does the same with everything that a 0.1.1 server stored for runs with an idempotency key.
- `StoredRunsWriterTest` checks that a run which uses nothing new is stored exactly as 0.1.1 stored it.
- `StoredTableTest` uses a PostgreSQL table that 0.1.1 created, and checks that this version doesn't change it.
- `StoreFromV011Test` runs the run store contract with a store that has only the methods of 0.1.1.
- Every run record, run graph and graph definition that the tests export, and every valid example in `spec/examples`, is checked against the schemas that each release published, in `spec/compat`.

The 0.1.1 resources were written by the release itself, with `sh compat/run-rolling.sh --write-resources`.

## Both versions at once: `run-rolling.sh`

While an application is being upgraded, or if it has to go back, 0.1.1 can find runs that 0.1.2 wrote. This check lets each version write runs, with the 0.1.1 release from Maven Central. It needs Docker for the PostgreSQL part, which is skipped without it.

0.1.1 finishes every run that uses nothing new, including graphs and runs that 0.1.2 resumed. It can also use a table and index that 0.1.2 created, and runs that only use tool policies, a model limiter or a limit on branches.

0.1.1 can't read a run once it has one of these:

- a user, a tenant or a conversation
- cached tokens in the usage of a model call, or a price for them
- a context budget, which every model that reports a context window gets, so always with Ollama, or a content store
- a segment, from a compaction or from resuming with a changed agent
- a loaded skill
- tools that a tool selector chose, or that the model found with a search

It then throws an `IllegalArgumentException` that names the field or entry, such as `Cannot read journal entry context_assembled version 1`, and changes nothing. A run of an agent that has skills or a tool search but used neither can be read, and its agent counts as changed.

**Don't let a 0.1.1 and a 0.1.2 server use the same store at the same time.** A server starts each run for its owner, so a 0.1.1 server can't read any run of a 0.1.2 server. It doesn't say so: it shows the run as `interrupted`, whatever it really is, and answers 409 to a resume. It refuses the idempotency keys of such runs with 422, and it doesn't know the keys of deleted runs, so a retry with one runs the request again.
