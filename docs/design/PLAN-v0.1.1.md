# LangBraid v0.2.0 plan

Status: draft, 2026-12-14. Requires [v0.1.0](PLAN-v0.1.0.md). Architecture and rules are in [PLAN.md](PLAN.md).

**Theme: many agents, from any language.** A team can combine agents in a graph, send telemetry where it chooses, and use the result from Python.

## Scope

| Area | Included |
|---|---|
| Agent graph | Steps, agents, routes, loops, parallel branches, pause and resume |
| Run records | Graph routes, nested approvals, fallbacks and costs |
| Telemetry | Tested collector setups, several destinations at once, cross-language traces |
| Polyglot | Server, Python client, MCP tools written in Python, Go and Rust |
| Streaming | HTTP streaming with reconnect |
| Agents | Nested approval, model fallback, cost limits |

**Not included:** Go and Rust clients, defining agents in other languages, visual graph editor, hosted service, Claude Code runtime, explanation reports or viewer.

## Agent graph

```java
Graph<Review> graph = Graph.builder("review", Review.class)
        .agent("write", writer, review -> review.prompt(), (review, text) -> review.withDraft(text))
        .step("check", ToolEffect.READ_ONLY, review -> check(review))
        .start("write")
        .edge("write", "check")
        .route("check", review -> review.accepted() ? Graph.END : "write", "write", Graph.END)
        .maxSteps(10)
        .build();
```

- **State** is an immutable record. Each step returns the next state.
- **Routes** declare every possible target. The graph fails to build if a target is missing, a step can't be reached or a loop has no step limit.
- **Parallel branches** each receive the same state. An explicit join function combines their results; there is no automatic merge.
- **Pausing:** if one branch needs approval, the others finish and are saved before the graph pauses.
- **Crash safety:** steps declare a `ToolEffect` and follow the same resume rules as tools. All branches write to one ordered journal, with the step path on each entry.
- **Reuse:** a graph can be run, streamed and used as a tool like an agent.
- **Drawing:** a definition exports to JSON and Mermaid. A finished run can be shown on top of it.

Nested approval comes first, because both graphs and agent-as-tool need it.

**Status:** the graph API is built, in `langbraid-core` (see [PLAN.md](PLAN.md#48-agent-graph)). An agent run by a graph can pause for approval and resume, and so can agents and graphs used as tools (M1 and M2). Decisions:

- A rejected step is skipped: the graph follows its edge or route with the state the step would have received. This also covers a `SIDE_EFFECT` step whose outcome is unknown after a crash.
- A parallel branch ends when it reaches `END`. The join receives the branches' final states by their first node, in the declared order.
- Each visit to a node has a path, such as `2:research/web/0:fetch`, which is how a resumed run finds the steps that already finished.
- The crash test in `RunStoreContract` runs a graph with a loop and two parallel branches, one needing approval, and crashes it at every journal write.

## Run records

Run records gain the new kinds of evidence added in this release:

- The graph path, and the state used to choose each route
- Nested approvals, with the agent or graph that asked
- Fallbacks, with the reason for leaving each model
- Cost, and the prices used to calculate it

The timeline and run graph show these too. Reports, run comparison, search and audit belong to a separate offering, described in [PLAN.md](PLAN.md#47-telemetry-and-run-records).

## Pluggable OpenTelemetry collectors

```text
Java runtime ─┐
Python client ├── OTLP ── OpenTelemetry Collector ──┬── traces backend
MCP tools ────┘                                     ├── metrics backend
                                                    └── any other destination
```

There are two plugin points, both standard OpenTelemetry:

1. **In the application:** any OpenTelemetry exporter, including several at once.
2. **In the Collector:** destinations are changed in its configuration, without changing or restarting the agent.

We provide:

- An optional setup helper for OTLP over gRPC or HTTP, with endpoint, headers, TLS and sampling. It honours the standard `OTEL_*` environment variables.
- Tested Collector configurations for Jaeger, Grafana Tempo with Prometheus, and one hosted OTLP backend, chosen in M0.
- A Collector example that removes sensitive fields and sends data to two destinations.
- Trace context passed through the server, the Python client and MCP tools. Tools show their own spans only if they are instrumented.

Adding a backend that accepts OTLP should need configuration only. We won't write a LangBraid exporter for each vendor.

## Polyglot support

### Server

`langbraid-server` exposes agents and graphs that a Java application registers. It can:

- Start, read, cancel and resume a run
- Stream events
- List and submit decisions
- Return the run record, timeline and run graph

**Streaming** uses server-sent events. A reconnecting client sends the last event ID it received. Recorded events are delivered again; lost text deltas are replaced by the completed message. Disconnecting does not cancel a run.

**Starting a run** accepts an idempotency key, so a client can retry safely.

**Security:** the server refuses to start without an authentication hook unless it is bound to the local machine for development. The application supplies user identity and decides who can read, resume or approve each run. The server takes the approver from the authenticated user, never from the request body.

### Languages

| Language | v0.2.0 | Later |
|---|---|---|
| Python | Client with sync, async and streaming use; MCP tool example | Native agent definitions, if needed |
| Go | MCP tool example, tested in CI | Client |
| Rust | MCP tool example, tested in CI | Client |

The HTTP API is described with OpenAPI. All clients must pass the shared example files in `spec/`, including unknown event types and interrupted streams. The Python client doesn't reimplement the agent loop.

### MCP

`langbraid-mcp` connects to local and HTTP MCP servers through the official Java SDK. Tools must be allow-listed and are `SIDE_EFFECT` by default. The application, not the MCP server, can assign a lower rating. If a tool's description or schema changes, a paused run that uses it won't resume without permission.

## Milestones

### M0: Decide the protocol

- Try run, stream, approve and resume over A2A, and compare it with a small HTTP API of our own
- Call one Python, one Go and one Rust MCP tool from a Java agent
- Choose the hosted telemetry backend to test

**Exit:** a written decision on the protocol, based on working prototypes.

**Status:** done; see [M0-FINDINGS-v0.2.0.md](M0-FINDINGS-v0.2.0.md). The server uses an HTTP API of our own. A2A could not resume a stream, deduplicate a retried start or return a run record. MCP tools in all three languages work over stdio, with MCP `2025-11-25` and `2026-07-28`. The hosted telemetry backend is Grafana Cloud.

### M1: MCP and stronger agents

- MCP tools, nested approval, model fallback and cost limits

**Exit:** a nested agent pauses, its process is killed, and it resumes. Tools in all three languages run in CI. Fallback never mixes partial output from two models.

**Status:** done.

- **Nested approval.** `agent.asTool(...)` now works for agents that require approval. A paused nested run pauses its caller, `PendingDecision.askedBy` names the agent or graph that asked, and resuming the caller passes each decision down to the run that waits for it, at any depth. The run store contract gained a `NESTED` crash scenario: it kills the process at every journal write and resumes.
- **Fallback.** `FallbackModel` moves to the next model only after a temporary failure with no output. The run record lists each fallback with its reason, and each attempt names its model.
- **Cost.** `Prices`, `AgentBuilder.prices` and `Limits.withMaxCost`. Each model call reserves its estimated input and maximum output before it starts. Records show each call's cost with its price, and each run's total.
- **MCP.** `langbraid-mcp` uses the MCP Java SDK 2.2.1. It speaks `2026-07-28` through the SDK's modern client, and falls back to the standard client. Tools are allow-listed and are side effects unless rated. A CI job builds the Python, Go and Rust tools in `examples/mcp-tools` and calls them from Java.
- The timeline and run graph show fallbacks, costs and nested waits.

### M2: Agent graph

- Graph API, validation, parallel branches, pause/resume and drawing
- Graph routes and nested approvals in the run record

**Exit:** a graph with a loop and two parallel branches, one needing approval, survives a process kill at every journal write. Its definition and completed run can both be drawn. The Python test from v0.1.0 also finds the cause of a fallback and an unexpected route using only the run record.

**Status:** done.

- The graph API, validation, parallel branches, pausing, resuming, drawing and the crash test were built before M1; see the status under [Agent graph](#agent-graph).
- **Routes in the run record.** A step whose route chose the next node has `route.targets`, next to `next` and the `output` state that chose it. The timeline says "routed to … from the output, of …", and run graph nodes carry `next` and `routeTargets`.
- **Why a decision was asked for.** Tool calls and steps that wait have `decisionReason`: `approval_required`, or `outcome_unknown` after a crash.
- **Graphs as tools.** `graph.asTool(...)` now works for graphs that pause, with nested decisions passed down as for agents.
- **The Python test.** `RunRecordCasesTest` writes run records for a rejected tool, a reached limit, a failed tool, an interrupted tool, a tool running when the process died, a fallback and an unexpected route. `spec/tests/test_run_records.py` explains each one from the record alone, using only Python's standard library. CI runs it after the Java build.

### M3: Server and Python

- Server, HTTP streaming, OpenAPI description and Python client

**Exit:** a Python program starts a graph, streams it, loses its connection, reconnects, approves a step and reads the run record, without duplicating the run. Access tests show that one user can't read or approve another's run.

**Status:** done.

- **Server.** `langbraid-server` serves registered agents and graphs on the JDK's HTTP server, with a virtual thread per request. See the [server guide](../guides/server.md).
- **Kept across restarts.** Owners, idempotency keys and events are kept in a run store under `langbraid-server/` IDs, so retries, reconnects and decisions work after a restart. A run that was running comes back as `interrupted`, and `POST /v1/runs/{id}/resume` continues it.
- **Run IDs chosen by the caller.** Core gained `RunOptions.withRunId`, so the server records a run's owner before the run starts. It also gained `Graph.readState` and `Graph.stateSchemaJson`, to take a graph's input as JSON.
- **Events.** Event IDs are kept events' positions in the server's log, so they are the same after a restart. Deltas are not kept. They get IDs such as `17.3`, and when their message completes, a kept `text` or `reasoning` event holds the whole text. `run-event.schema.json` gained `id`, `text` and `reasoning`.
- **OpenAPI.** The API is in [`spec/server.openapi.json`](../../spec/server.openapi.json) and served at `/v1/openapi.json`. A test checks that it lists every route.
- **Python client.** [`clients/python`](../../clients/python) has sync, async and streaming use, with only the standard library. It passes the shared stream examples in [`spec/streams`](../../spec/streams).
- **Exit test.** `PythonClientTest` starts a server and runs `clients/python/tests/scenario.py`. It checks that the run and the approved step each ran once, and that bob gets 404 when reading, streaming or approving alice's run. `LangbraidServerTest` covers the other access rules, idempotency keys, reconnecting, restarts, interrupted runs and cancelling.
- **Not done.** Server instances can't share a store. There is no rate limiting, and TLS is left to a reverse proxy. The security review is a release criterion, not part of M3.

### M4: Collectors and release

- Collector configurations, setup helper, cross-language traces and guides

**Exit:** all release criteria pass.

**Status:** done, apart from two release criteria that need outside action: a live Grafana Cloud test, and an independent security review. Details are below and under the release criteria.

- **Setup helper.** `langbraid-otel-setup` has `OtlpTelemetry`, which sets up OTLP over gRPC or HTTP with endpoint, headers, TLS, mutual TLS and sampling. What it sets are defaults: the standard `OTEL_*` variables and `otel.*` system properties take precedence. `langbraid-otel` still needs only the OpenTelemetry API.
- **Collector setups.** [telemetry/](../../telemetry) has four:
  - Jaeger
  - Tempo with Prometheus, using Prometheus's own OTLP receiver
  - one that removes content and sends to two destinations
  - Grafana Cloud

  CI starts each of the first three with Docker, sends a run and reads it back: traces from Jaeger and Tempo, metrics from Prometheus. The Grafana Cloud configuration is only validated. No account was available, so M0's choice of Grafana Cloud is still untested live.
- **Cross-language traces.**
  - `TraceContext` reads and writes trace context with the application's propagators.
  - `LangbraidServer.Builder.runContext` runs each segment in the trace of the request that started it.
  - `McpServers.Builder.callMeta` sends the trace in each tool call's `_meta`.
  - The Python client sends `traceparent` when OpenTelemetry is installed.
  - A resumed segment joins a trace from another process instead of starting its own.
  - `CrossLanguageTraceTest` checks in Jaeger that a Python client, the Java runtime and a Python MCP tool share one trace, each span under its caller.
- **Compatibility with 0.1.0.**
  - [compat/](../../compat) builds the 0.1.0 examples and runs the 0.1.0 tests, unchanged, against this version. All pass but one, which is left out because it checks a restriction that M1 lifted on purpose. The 0.1.0 store test inherits the current `RunStoreContract`, so it also runs the new crash tests.
  - `StoredRunsFromV010Test` reads, exports and resumes journals that the 0.1.0 release wrote.
  - The records that tests export, and the spec examples, are also checked against the 0.1.0 schemas.
- **Crash tests.** The store contract gained a graph used as a tool, crashed at every journal write.
- **Security review.** Six findings were fixed; see [SECURITY-REVIEW-v0.2.0.md](SECURITY-REVIEW-v0.2.0.md).
- **Guides.** Updated: Telemetry, Server, MCP, the Python client and the spec README.

## Release criteria

- [x] Agents and stored runs from v0.1.0 work without changes, or a tested migration is provided. No migration is needed: see [compat/](../../compat) and `StoredRunsFromV010Test`. One change is deliberate: an agent that needs approval can now be used as a tool, where 0.1.0 refused it.
- [x] The telemetry destination can be changed, or a second one added, through configuration only. The `OTEL_*` settings override `OtlpTelemetry`, and the Collector setups route to one or two destinations.
- [x] One trace covers a Python client, the Java runtime and an instrumented tool in another language: `CrossLanguageTraceTest`, in CI with Jaeger.
- [x] All crash tests pass for nested agents and graphs, including a graph used as a tool.
- [x] v0.1.0 run record readers still work with v0.2.0 records. Records are checked against the 0.1.0 schemas, in `spec/compat/v0.1.0`.
- [x] The Python client passes the shared tests in `spec/`.
- [ ] The server has had a security review. One was done while building it, and its six findings are fixed: [SECURITY-REVIEW-v0.2.0.md](SECURITY-REVIEW-v0.2.0.md). An independent review is still advised before release.

**If the release is too large,** move the server and Python client to v0.3.0 and release graphs, MCP and collectors first. Tools in Python, Go and Rust would still work through MCP.
