# v0.2.0 M0 findings

Date: 2026-12-19. Milestone: [v0.2.0 M0](PLAN-v0.1.1.md#m0-decide-the-protocol). The prototypes were removed once M3 had its own server; they are in the history at commit `063de15`, under `spikes/v0.2.0-m0`. The MCP tools live on in [examples/mcp-tools](../../examples/mcp-tools/README.md).

## Status

| Task | Status |
|---|---|
| Try run, stream, approve and resume over A2A, and compare it with an HTTP API of our own | Done. Both prototypes run the M3 exit scenario against the same graph. |
| Call one Python, one Go and one Rust MCP tool from a Java agent | Done, over stdio. Not yet in CI, which is part of M1. |
| Choose the hosted telemetry backend to test | Grafana Cloud. **Not tried live**: no account was available. M4 tests it. |
| **Exit:** a written decision on the protocol, based on working prototypes | This document. |

## Decision: an HTTP API of our own

`langbraid-server` serves its own HTTP API, described with OpenAPI, as [PLAN-v0.1.1.md](PLAN-v0.1.1.md#server) describes. A2A is not the server protocol in v0.2.0. An A2A adapter could come later as a separate module, for working with other agent frameworks, with its limits documented.

### How they were compared

Both prototypes serve the same graph through the same run service, so only the protocol differs. The graph has three steps:

1. An agent drafts an order.
2. A slow check runs.
3. `send`, a `SIDE_EFFECT` step, needs approval.

The A2A prototype uses the official Java SDK 1.6.0.Final with A2A 1.0 over JSON-RPC. Both clients use plain HTTP, as the Python client will.

The scenario is the M3 exit criterion, run in this order:

1. Alice starts a run and streams it.
2. The connection drops after the draft step.
3. Alice retries the start.
4. Bob tries to read and stream the run.
5. Alice reconnects after the run has paused.
6. Bob tries to approve the step.
7. Alice approves it, sending a body that claims `"decidedBy": "mallory"`.
8. The run completes.
9. Alice sends the same decision again.
10. Alice reads the run record.

The results were the same in three runs:

| Check | Own HTTP API | A2A |
|---|---|---|
| Retried start | Same run | **New task**; the prototype mapped it to the same run |
| Bob reads, streams or approves | 404 | "Task not found" |
| Reconnect | Continues after `Last-Event-ID` | **SSE IDs restart at 0.** A snapshot of the task comes first. |
| Events lost or repeated after reconnect | None | None lost; **6 of 10 repeated**. The client must remove them by message ID. |
| Stream when the run pauses | Ends with an `end` event carrying the status and pending decisions | **Stays open** with nothing more to send, until the client gives up |
| Text after a late reconnect | One `text` event with the whole text | The whole text, as 4 artifact parts |
| Approver recorded | `alice` | `alice` |
| Same decision sent twice | 409 | Error: the task is finished |
| Run record | `GET /v1/runs/{id}/record`, 2,594 bytes | **Not available.** `GetTask` returns 9,734 bytes of task. |
| Bytes streamed for the whole run, including the reconnect | 4,648 | 26,875 |
| Times the side effect ran | 1 | 1 |

### Why not A2A

1. **A retried start makes a second task.** A2A has no idempotency key. The message ID is the closest thing, and the SDK does not deduplicate on it. The prototype mapped message IDs to runs, so the run was not repeated, but the client was left with a second task that never finishes.
2. **A stream can't be resumed.** SSE IDs count events within one HTTP response, so `Last-Event-ID` means nothing on a new connection. `SubscribeToTask` sends a snapshot and then new events. The snapshot holds every message so far, so it grows with the run, and it repeats what the client already has.
3. **A paused task leaves subscriptions open.** Subscribing to a task that awaits input returns the snapshot and then waits. A client must read the state in the snapshot to know it should stop.
4. **Decisions and run records have no place in A2A.** Decisions travel as an untyped data part in a follow-up message. Run records, timelines and run graphs would need an A2A extension or a second API.
5. **The server would keep two sets of state.** The SDK keeps tasks, with their full history, in its own task store and event queues, in memory by default. A durable server would need a second store that repeats the journal and stays consistent with it after a crash. Our API takes everything from the journal and an event log.
6. **It is heavy.** The A2A server and client add 23 jars (6.5 MB), including protobuf, Gson, the CDI API and Mutiny Zero. The SDK expects Quarkus or another CDI container. To run it on the JDK's HTTP server, the prototype had to wire six objects by hand, register a transport through `ServiceLoader`, and send an `A2A-Version` header. Without that header the server assumes version 0.3 and refuses the request.

### What A2A did well

- A `TaskAuthorizationProvider` made other users' reads, subscriptions and messages fail as "Task not found", just as our API's 404s do.
- The `input-required` state fits a pause well. The approver came from the authenticated user in both prototypes.
- Cancellation, agent cards and push notifications come with it.
- Artifact chunks build up in the task, so a late client still gets the whole text.

### What our API keeps from the prototype

- **Event IDs are assigned by the server, per run.** `RunEvent.sequence` starts again at 0 when a run resumes, so it can't be the SSE ID.
- **Nested agents' events carry the child run's ID.** An operation ID is unique only together with that run ID.
- **Completed text is sent once.** When a reconnecting client asks for events of a message that has already completed, its text deltas become one `text` event.
- **Idempotency keys belong to a user**, so two users can't collide.
- **Hidden runs look missing.** A user who may not see a run gets 404 for reads, streams and decisions.
- **A repeated decision gets 409.** The approver comes from authentication, and a `decidedBy` field in the body is ignored.

The prototype did not try:
- cancelling a run
- restarting the server process: its event log and idempotency keys were in memory
- choosing an HTTP server for production
- writing the OpenAPI description

These are M3 work.

## MCP tools in three languages

A Java agent called one tool in each language over stdio. The Java side used MCP Java SDK 2.2.1 with its Jackson 2 module. That module works with our pinned Jackson 2.21.10 and adds 9 jars (4.0 MB), mostly Reactor and a JSON Schema validator.

| Language | SDK | Tool | Started in |
|---|---|---|---|
| Python | `mcp` 2.4.0, run with `uv run --script` | `word_count` | 2.2 to 2.4 s, mostly uv |
| Go | `go-sdk` v1.9.1 | `sha256` | 27 to 86 ms |
| Rust | `rmcp` 3.16.0 | `reverse` | 40 to 370 ms |

- **Servers' hints change nothing.** All three tools said they were read-only. The application rated `word_count` and `reverse` as `READ_ONLY` and left `sha256` at the default, so `sha256` was offered as `SIDE_EFFECT`. This follows the rule in [PLAN.md](PLAN.md#8-security): only the application can lower a rating.
- **Protocol revision.** The SDK's standard client and all three servers agreed on `2025-11-25`. The SDK's separate `io.modelcontextprotocol.modern` client speaks `2026-07-28`, and all three servers support that revision too. The Python server lists only `2026-07-28` when asked, yet it still accepts the older handshake.
- **Recommendation for M1:** use the modern client, and fall back to the standard one for servers without `2026-07-28`. Check before the release whether the modern API has settled.
- **For CI in M1:**
  - Pin `rmcp`: its API changed between releases, for example `ServerInfo` became `ServerConfig`.
  - Pin Go 1.25 or build in Docker.
  - Keep the Python dependencies in the script, so the example needs no virtual environment.

## Hosted telemetry backend: Grafana Cloud

M4 tests one hosted backend through its [OTLP endpoint](https://grafana.com/docs/grafana-cloud/send-data/otlp/send-data-otlp/), and Grafana Cloud is the one. Reasons:

- **Same queries as our local setup.** It is the hosted version of the Tempo and Prometheus setup we test anyway: traces go to Tempo and metrics to Mimir, which is Prometheus-compatible. The same queries can check both setups.
- **No vendor exporter needed.** It accepts OTLP directly and authenticates with a header, which tests the setup helper's headers option.
- **Free for CI.** Its free plan has no time limit and keeps data for 14 days, which is enough for CI.

M4 must allow for two things:

- The endpoint accepts only OTLP over HTTP with protobuf, not gRPC. The setup helper and Collector example must use OTLP over HTTP for it.
- The endpoint's host depends on the stack and region, so it must be configurable.

**Fallback: New Relic.** It takes [OTLP over gRPC or HTTP](https://docs.newrelic.com/docs/opentelemetry/best-practices/opentelemetry-otlp/) and has a free allowance of 100 GB a month. It recommends delta temporality for metrics, which would test that setting too.

**Not yet tried:** no account was available. M4's exit test must send a trace and a metric through the Collector and read both back.

## Plan changes

- [PLAN.md](PLAN.md#12-open-decisions) section 12: the server protocol is decided, and the MCP revision is updated.
- [PLAN-v0.1.1.md](PLAN-v0.1.1.md#m0-decide-the-protocol): M0 status.
