# LangBraid v0.1.0 plan

Status: draft, 2026-12-14. Architecture and rules are in [PLAN.md](PLAN.md).

**Theme: one dependable agent that can be observed.** A Java developer can build an agent on any of the five providers, stream its output, require approval, resume it after a crash and see what happened.

## Scope

| Area | Included |
|---|---|
| Agents | Builder, agent loop, function tools, agent-as-tool, typed output, limits, interceptors |
| Providers | Claude, OpenAI, Gemini, Ollama, Hugging Face |
| Streaming | Text, tool, approval and completion events; cancellation |
| Durability | Journal, approval, resume, in-memory and Postgres stores |
| Telemetry | OpenTelemetry traces and metrics, sent through any standard exporter |
| Run records | Versioned JSON export with redaction, readable timeline, run graph |
| Polyglot groundwork | Versioned JSON formats for run records, events and run graphs |
| Testing | Scripted model, record/replay, contract tests |

**Moved to v0.2.0 to make room for OpenTelemetry:** model fallback and cost limits. Token usage is still recorded for every call.

**Not included:** graph API, MCP, server, other language clients, nested approval, explanation reports.

## Streaming

```java
RunResult<String> result = writer.run("Write a note about archiving", event -> {
    switch (event) {
        case RunEvent.TextDelta text -> print(text.text());
        case RunEvent.AttemptDiscarded discarded -> clear(discarded.callId());
        case RunEvent.ToolStarted tool -> show("Running " + tool.toolName());
        default -> { }
    }
});
```

`RunEvent` is not sealed, so new events can be added without breaking applications. The `default` branch is required.

Every event has a run ID, a call ID and the ID of its parent call, so output from a nested agent can be told apart. Events from one run are delivered one at a time.

For typed output, partial JSON is streamed as provisional text. Only the returned object is validated.

Cancelling a run stops new calls and interrupts active ones. The run returns `RunResult.Cancelled` without waiting for a tool that ignores the interrupt. The run record shows such a tool as `interrupted`, because its outcome is unknown, and anything it does afterwards is not recorded.

## Telemetry

| Operation | Span | Main metrics |
|---|---|---|
| Agent run | One per run segment | Duration, outcome |
| Model call | Child of the run | Duration, time to first output, tokens, errors |
| Tool call | Child of the run | Duration, errors |
| Nested agent | Child of the tool call | Same as an agent run |

- The application passes in its `OpenTelemetry` instance, so any exporter or collector it has configured works.
- A paused run ends its span. Resuming starts a new trace linked to the earlier one, so no span stays open for days.
- Prompt and tool content is excluded unless explicitly enabled.
- Metrics never use run IDs or user input as labels.

## Run records

A run record is the public, documented export of a run. The journal behind it stays internal. The record must be enough to answer these questions later:

- What exactly was sent to the model, and which tools could it choose from?
- Which model response led to each tool call?
- What did the tool receive and return?
- Who approved or rejected it, and why?
- Was there a retry, a repair attempt or a limit?

`RunTimeline` prints a record as readable text. `RunGraph` exports its calls as JSON and Mermaid. Both read only the run record, which checks that the export is complete.

Tool results can include sources (title and URI). Applications can redact fields on export. Redacted and unrecorded values are marked differently. Records can be exported from finished, paused and failed runs.

## Milestones

Each milestone starts only when the previous exit criteria pass.

### M0: Prove the risky parts

- Maven build on Java 21, with CI on Java 21 and 25
- Throwaway streaming, tool-calling loops against Claude and Ollama
- First draft of the JSON formats in `spec/`
- Decisions on the JSON library and provider SDKs, recorded in [M0-FINDINGS.md](M0-FINDINGS.md)

**Exit:** both loops stream and complete a two-tool task, Claude's reasoning content is returned correctly, and no provider types reach the core.

### M1: Agent core

- Agent builder, loop, tools, typed output, streaming, cancellation, limits and interceptors
- In-memory journal, scripted model, run record export and `RunTimeline`

**Exit:** the first example in PLAN.md runs offline. Tests verify the exact model request, event order, parallel tool order, cancellation and every limit.

**Status (2026-12-15):** exit criteria pass on Java 21; Java 25 runs in CI only. Code is in `langbraid-core` and the new `langbraid-test` module. Approval, resume and `AwaitingDecision` are left to M3. Changes to the draft formats: the run record gained a shared `conversation` definition, `changedRequest` and redactable `error` on attempts, and model calls with no attempts (when an interceptor answers); events gained `run_started`.

### M2: Claude and Ollama

- Both provider modules, contract tests and record/replay

**Exit:** the same streaming example runs on both by changing only the model. Each also demonstrates one native feature.

**Status (2026-12-15):** passes for Ollama; **Claude still needs one live run.**

- Modules: `langbraid-anthropic` (`ClaudeModel`), `langbraid-ollama` (`OllamaModel`), and in `langbraid-test` the `ChatModelContract`, `HttpCassette`, `RecordingModel` and `ReplayModel`. `examples/` replaces the M0 spikes.
- Ollama: the contract was recorded live with `qwen3:1.7b`, and `StreamingExample` and `OllamaStructuredOutputExample` ran live. Native feature: structured output through Ollama's `format` field.
- Claude: the contract runs against hand-written streams (marked `hand-written` in each cassette), because no credentials were available. Native feature: streamed reasoning summaries with effort control (`ClaudeReasoningExample`). Requests also turn on prompt caching and, for models that support it, Anthropic's server-side refusal fallback; both are untested against the live API.
- To finish: run `StreamingExample` with `claude`, and record the Claude cassettes with `-Dlangbraid.cassettes=record` (see [examples/README.md](../../examples/README.md)).

### M3: Approval and crash safety

- Approval, resume, idempotency keys, fingerprints and Postgres store

**Exit:** the approval example pauses, its process is killed, and a new process completes it. Crash tests show no silent repeat of a `SIDE_EFFECT` tool, and two workers resuming one run produce one winner.

**Status (2026-12-15):** exit criteria pass on Java 21.

- API: `AgentBuilder.requireApproval`, `Agent.resume`, `RunResult.AwaitingDecision`, `PendingDecision` and `Decision` (approve, reject with a reason, replace arguments), `ChangedAgentException` and `RunOptions.allowingChangedAgent()`. Resuming a finished run returns its recorded result.
- Tools that don't need approval run before the run pauses. Arguments are checked before a person is asked and again before the tool runs. A tool interrupted by a crash runs again only if it is read-only or idempotent (with the same idempotency key); otherwise the run asks a person with reason `outcome_unknown`.
- Limits on model calls and tokens count every segment of a run; the time limit applies to each segment, so time spent paused doesn't count.
- `langbraid-postgres` adds `PostgresRunStore`, using plain JDBC. `RunStoreContract` in `langbraid-test` is the store contract. It includes the crash tests, which stop the run before and after every journal write, with and without approval, and then resume it. It passes for the in-memory store and for PostgreSQL 17 in Docker.
- `ApprovalExample` paused on Ollama, its process was killed with `kill -9`, and a new process resumed it from PostgreSQL and saved the note once.
- Journal times are kept to the microsecond, so databases store them unchanged.

### M4: Telemetry and run graph

- `langbraid-otel`, `RunGraph` export and one example that sends OTLP to an OpenTelemetry Collector

**Exit:** one trace shows a run, its model calls, parallel tools and a nested agent with correct parents. A paused and resumed run has linked traces. Stopping the collector does not fail or noticeably delay a run. Trace IDs can be matched to the run record.

**Status (2026-12-15):** exit criteria pass, with one part checked only in tests.

- Core: `RunObserver` hooks in `core.observe`. Observer failures are logged and never affect a run. Each segment's trace ID is journaled and exported as `run.traceIds`, and the timeline prints it.
- `langbraid-otel` adds `OpenTelemetryObserver`, which depends only on the OpenTelemetry API. Spans: `invoke_agent`, `chat` and `execute_tool`, with GenAI attribute names. A nested agent is a child of its tool's span, and the tool's span is current while the tool runs. A resumed segment starts a new trace linked to the previous one. Content is recorded only with `withContent()`. Metrics: `gen_ai.client.operation.duration`, `gen_ai.client.token.usage`, `langbraid.model.time_to_first_output`, `langbraid.run.duration` and `langbraid.tool.duration`, never labelled with run IDs or input.
- `RunGraph` exports JSON (in the `spec/run-graph.schema.json` format) and Mermaid, built only from the run record.
- Tests against the OpenTelemetry SDK check parents for parallel tools and a nested agent, linked traces after a resume, trace IDs in the record, metric attributes, and that a stalled exporter does not slow runs.
- `TelemetryExample` sent its trace over OTLP to `otel/opentelemetry-collector` 0.167.0, and the collector's trace ID matched the run record. With the collector stopped, the run finished normally and export errors were only logged. **Not seen live:** with `qwen3:1.7b`, the model answered without calling the nested advisor agent in two runs, so the nested span was checked only in the tests.

### M5: Remaining providers and release

- OpenAI, Gemini and Hugging Face
- Quickstart, provider, streaming, telemetry and plugin guides
- Published artifacts

**Exit:** all release criteria pass.

**Status (2026-12-15):** the work is done, but **not every release criterion passes yet** (see below). Nothing has been published.

- Providers: `langbraid-openai` (`OpenAiModel`, Responses API through the OpenAI SDK 5.3.0), `langbraid-gemini` (`GeminiModel`, Google Gen AI SDK 2.9.0) and `langbraid-huggingface` (`HuggingFaceModel`, the router's Chat Completions API over `java.net.http`, with no SDK). Each passes `ChatModelContract` and its own tests, 21 per module.
- No credentials were available, so the three new contracts, like Claude's, run against hand-written streams (marked `hand-written`) built from each API's documented events. The requests in those cassettes are what the modules really send. **All four API providers still need recording live** with `-Dlangbraid.cassettes=record`.
- Native features, each with an example: OpenAI's reasoning summaries with encrypted reasoning carried between calls and nothing stored at OpenAI (`store: false`); Gemini's thinking levels and thought signatures, sent back unchanged; Hugging Face's choice of inference provider or policy (`provider("fastest")`).
- **Gemini makes one attempt.** Confirmed as M0 asked: every request sets `retryOptions.attempts` to 1, so it also holds for a client the application supplies, and a test checks that a 503 leads to one HTTP request.
- OpenAI tool and output schemas are sent with `strict: false`, because strict mode requires every field and LangBraid's optional fields aren't required. LangBraid validates the answer itself. Hugging Face does the same for `response_format`.
- Guides in [docs/guides](../guides/README.md): quickstart, providers, streaming, telemetry, plugins and releasing. The quickstart's code is `QuickstartExample`, so it is compiled with every build.
- Publishing: `langbraid-bom`, Maven Central metadata in the parent POM, a `release` profile (sources, Javadoc without `internal` packages, GPG signing, `central-publishing-maven-plugin` with `autoPublish` off) and a tag-triggered `Release` workflow. `mvn -P release verify -Dgpg.skip` builds every artifact. The BOM has no parent, so that importing it doesn't import the build's own version pins.

## Release criteria

- [ ] All five providers pass the contract tests, including streaming, for the capabilities they report. *They pass against recorded traffic; only Ollama's was recorded live. Record Claude, OpenAI, Gemini and Hugging Face.*
- [ ] A new developer builds a streaming agent with a tool from the quickstart in 15 minutes. *The quickstart is written and its code compiles; it needs someone new to try it.*
- [x] Crash tests pass on the Postgres store.
- [x] A recorded run can be replayed offline and gives the same timeline.
- [x] Run record, event and run graph files validate against the schemas in `spec/`.
- [ ] A small Python test finds the cause of a rejection, a reached limit, a failed tool and an interrupted tool using only the run record. *Not written yet.*
- [x] Redacting a run record doesn't affect resuming the run.
- [x] The core depends only on SLF4J and the chosen JSON library.
- [ ] Control of `appsthatmatter.uk` is verified with Maven Central. *Steps are in [releasing.md](../guides/releasing.md).*

**If the release is too large,** ship OpenAI, Gemini and Hugging Face in v0.1.1. Do not cut streaming, crash tests or the JSON formats, which are hard to add later.
