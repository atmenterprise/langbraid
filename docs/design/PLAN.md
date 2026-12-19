# LangBraid plan

Status: draft, 2026-12-14. Nothing is built yet.

This document covers the goals and architecture. Release scope is in [v0.1.0](PLAN-v0.1.0.md) and [v0.2.0](PLAN-v0.1.1.md).

## 1. What we are building

LangBraid is a framework for building LLM agents that are easy to write, safe to pause and resume, and testable without calling a model. The core is a Java 21+ library. Python, Go and Rust connect to it through language-neutral formats and protocols.

A developer creates an agent from a model, instructions and tools. Tools, model providers and other agents plug in through small public interfaces. Each provider is called through its own SDK or HTTP API, so its specific features stay available.

**Initial providers:** Claude, OpenAI, Gemini, Ollama and Hugging Face.

### Goals

1. A useful agent fits in one short, readable file.
2. Tools, models and agents can be added without changing the core.
3. A run can wait for a person, survive a restart and continue without silently repeating a side effect.
4. Agent behaviour can be tested offline and repeatably.
5. Every run records enough evidence to be explained later: what was sent, what came back, which rule or person decided, and what happened next.
6. Output and progress can be streamed from any run.
7. Telemetry uses OpenTelemetry and can go to any compatible collector or backend.
8. Agents can be combined into explicit graphs that can be checked, drawn, paused and resumed.
9. Python, Go and Rust applications can run LangBraid agents and supply tools to them.

### Not goals for v0.1.0

- A public graph API or support for other languages (both start in v0.2.0)
- Vector stores, document loaders or a retrieval pipeline (search is a tool the application supplies). [PLAN-v0.1.2.md](PLAN-v0.1.2.md) later adds small `Retriever` and `EmbeddingModel` interfaces and one pgvector adapter. Document loaders and adapters for many vector databases remain non-goals.
- Image, audio or video generation
- A managed cloud service, scheduler or user interface
- Explanation reports, run search or audit retention (see section 4.7)
- Matching LangChain's number of integrations

Applications that use LangBraid are planned in their own repositories.

## 2. Shortcomings we are answering

These are common complaints about LangChain-style frameworks. Some have improved in recent versions, so each answer below is a rule we can test, not a marketing claim.

| Complaint | LangBraid rule | How we prove it |
|---|---|---|
| Hidden prompts | No text reaches the model without the developer being able to see and replace it. Text the framework needs, such as a schema-repair message, is a documented default. | Tests compare the complete outgoing request |
| Too many abstractions | One agent loop. No chains, expression language or generated proxies. | The quickstart uses only `Agent`, `Tool` and a model |
| Provider features are lost | Typed options per provider, and provider-specific content is preserved between turns | Provider tests cover at least one native feature each |
| Hard to debug | Every run has an ordered journal of model calls, tool calls and decisions | A recorded run can be replayed offline |
| Frequent breaking changes | Small stable API; unstable types are marked `@Experimental` | CI compares the public API with the last release |
| Dependency bloat | One module per provider | CI checks the core's dependency list |

## 3. Developer experience

This is the main design target. If a later decision makes this code worse, reconsider the decision.

A typed agent with one tool:

```java
Tool search = Tools.of("search_docs", "Search the local documents",
        SearchInput.class, ToolEffect.READ_ONLY, (in, ctx) -> search(in.query()));

Agent<Note> researcher = Agent.builder("researcher")
        .model(model)
        .instructions("Answer only from the documents you find.")
        .tools(search)
        .output(Note.class)
        .build();

Note note = researcher.call("How does archiving work?");
```

Another agent used as a tool, with a person approving the save:

```java
Tool save = Tools.of("save_note", "Save a note", SaveInput.class, ToolEffect.IDEMPOTENT,
        (in, ctx) -> save(in.title(), in.body(), ctx.idempotencyKey()));

Agent<String> writer = Agent.builder("writer")
        .model(model)
        .instructions("Research the topic, then save a note.")
        .tools(researcher.asTool("Research a topic in the documents"), save)
        .requireApproval("save_note")
        .store(store)
        .limits(Limits.of(20, Duration.ofMinutes(5)))
        .build();

switch (writer.run("Write a note about archiving")) {
    case RunResult.Completed<String> done -> show(done.output());
    case RunResult.AwaitingDecision<String> waiting -> show(waiting.pending());
    case RunResult.LimitReached<String> stopped -> show(stopped.limit());
    case RunResult.Cancelled<String> cancelled -> show("Cancelled");
}
```

Continuing later, possibly in another process:

```java
writer.resume(runId, List.of(pending.approve(user)));
```

- `call` returns the output, or throws if the run can't complete in one go.
- `run` returns every expected outcome as a type. Provider and programming failures are exceptions.

## 4. Architecture

```text
Application
    │
  Agent ── instructions, tools, limits, output type
    │
  Agent loop ── interceptors ── ChatModel ── provider SDK or HTTP
    │                     └──── Tool ─────── function, MCP tool, another agent
  RunStore (journal) ── memory or Postgres
```

### 4.1 The agent loop

1. Build the request from the instructions, the conversation and the available tools.
2. Check the limits, then call the model.
3. If the model returns a final answer, validate it and finish.
4. If it asks for tools, validate their arguments and run the ones that don't need approval.
5. If any need approval, save and return `AwaitingDecision`.
6. Add the results to the conversation and repeat.

Tool calls in one turn run in parallel on virtual threads, and their results keep the model's order. An agent can require sequential tools. `StructuredTaskScope` is not used because it is still a preview API in Java 21.

A tool failure is returned to the model as an error result unless the tool marks it as fatal. Error text shown to the model excludes stack traces.

### 4.2 Extension points

```java
interface ChatModel {
    ModelInfo info();
    ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException;
}

interface Tool {
    ToolSpec spec();
    ToolOutput call(String argumentsJson, ToolContext context) throws Exception;
}

record ToolSpec(String name, String description, String inputSchemaJson, ToolEffect effect) {}
enum ToolEffect { READ_ONLY, IDEMPOTENT, SIDE_EFFECT }

interface ToolProvider { List<Tool> tools(RunContext context); }

interface ModelInterceptor {
    ChatResponse intercept(ChatRequest request, CallContext context, Next next) throws ModelException;
}

interface ToolInterceptor {
    ToolOutput intercept(Part.ToolCall call, ToolContext context, Next next) throws Exception;
}

interface RunStore {
    void append(RunId run, long expectedSequence, List<JournalEntry> entries) throws ConflictException;
    List<JournalEntry> read(RunId run);
}

sealed interface RunResult<T> {
    record Completed<T>(RunId run, T output, Usage usage) implements RunResult<T> {}
    record AwaitingDecision<T>(RunId run, List<PendingDecision> pending, Usage usage) implements RunResult<T> {}
    record LimitReached<T>(RunId run, Limit limit, Usage usage) implements RunResult<T> {}
    record Cancelled<T>(RunId run, Usage usage) implements RunResult<T> {}
}
```

Plugin rules:

- Plugins are passed to the builder explicitly. There is no classpath scanning.
- Interceptors run in the order given; the first one is outermost. They can change, block or observe a call, which is how guardrails and telemetry are built.
- Two tools with the same name fail the build, or the run if they come from a `ToolProvider`.
- A `ToolProvider` is asked for its tools once, when a run starts. They stay fixed for that run.
- Public signatures contain no provider SDK or JSON library types. JSON is passed as strings.
- `langbraid-test` includes contract tests that any `ChatModel` or `RunStore` can run. `ChatModelContract` replays recorded HTTP traffic, so provider tests run offline and also check the exact request sent. Run them with `-Dlangbraid.cassettes=record` to record again against the real service.

### 4.3 Messages and provider features

Messages contain typed parts: text, image input, tool call, tool result, reasoning, and an opaque provider part. Any part a model produces can also carry provider data, such as a reasoning signature. Both are stored and returned unchanged to the provider that created them, and left out when a run moves to another provider.

**A conversation is append-only.** Instructions, tools and earlier messages never change during a run. [Newer Claude models](M0-FINDINGS.md) can reject reasoning if anything before it was edited. Repairs and reminders are therefore added as new messages. Compaction therefore starts a new segment: a new conversation that begins with a journalled summary and drops the old reasoning. See [PLAN-v0.1.2.md](PLAN-v0.1.2.md#compaction-in-segments).

`ModelInfo` reports capabilities such as tools, structured output and image input. An agent that needs a missing capability fails with a clear error and is never silently downgraded.

Agents won't behave identically on every provider. The contract tests define what *is* the same: message order, tool-call matching, error types, usage reporting and streaming.

### 4.4 Structured output

Output types are Java records. LangBraid generates the JSON Schema and uses the provider's native structured output when available. Otherwise it asks through a tool call. Invalid output gets one repair attempt by default, then fails with the raw output attached.

v0.1.0 supports strings, numbers, booleans, enums, lists, optional fields and nested records. Other types fail when the agent is built.

### 4.5 Streaming

`ChatModel` blocks and passes partial output to a callback, which suits virtual threads and keeps one code path. `run` and `resume` accept an event callback for text, tool, approval and completion events.

- The returned result is authoritative. Streamed text is provisional until its model call completes.
- If a call is retried after streaming some text, an event tells the consumer to discard that attempt.
- Text deltas are not written to the journal. Completed messages are.
- A slow callback slows the run; events are not silently dropped.
- Output checks run after streaming has begun. An agent whose output must be checked first can hold its text until the check passes.

### 4.6 Limits, retries and fallback

- **Limits** cover model calls, tokens, elapsed time and nested-agent depth, plus cost from v0.2.0. Nested agents share the parent's limits.
- **Cost limits** (v0.2.0) use prices supplied by the application. Setting a cost limit without a price fails the build. Before a call, the loop reserves its estimated input plus maximum output cost. Input is an estimate, so a small overshoot is possible.
- **Retries** belong to LangBraid. SDK retries are turned off so attempts don't multiply and every attempt is recorded.
- **Fallback** (v0.2.0) is a `ChatModel` that tries models in order for temporary failures. It does not switch after partial output has been streamed.

### 4.7 Telemetry and run records

These answer different questions and use different data:

| | Telemetry | Run record |
|---|---|---|
| Question | Is the system healthy, fast and affordable? | Why did this run do that? |
| Source | OpenTelemetry spans and metrics | Exported from the run journal |
| Complete? | May be sampled or dropped | Never sampled |
| Prompt content | Off by default | Included unless redacted; the application controls access |

They share run and call IDs, so a person can move from a slow trace to the matching run record.

**Telemetry.** `langbraid-otel` depends on the OpenTelemetry API, and the application supplies the configured SDK. LangBraid does not invent its own exporter interface: standard OpenTelemetry exporters are the plugin point. A telemetry failure never fails a run.

**Run records.** A record holds recorded facts: requests, available tools, model responses, tool arguments and results, sources, approvals, limits and retries. A model's own reasoning text is labelled as the model's account, because it may not reflect the real cause of its answer.

The framework records runs. Interpreting them is a separate concern:

| Layer | Contents | Where |
|---|---|---|
| Journal | What resume needs, in an internal format | Framework |
| Run record | Versioned, documented JSON export of a run | Framework |
| Timeline and run graph | Basic views for developers, built from the run record | Framework |
| Explainability | Reports, run comparison, search, viewer, audit and retention | Separate offering |

**The journal and run record are kept apart** so crash recovery can change without breaking outside readers. They can also have different lifetimes: a journal may be deleted once a run ends, while a record may be kept for years. Outside tools read only the run record.

**Redaction** is applied on export and doesn't affect resume. A record distinguishes *redacted* from *not recorded*, so a reader never mistakes one for the other.

**The separate offering** will have its own repository and plan. It starts only when the run record is stable and a real user needs more than the timeline. The framework must never depend on it, and the timeline must remain useful without it.

### 4.8 Agent graph

There are two related features:

- **Run graph (v0.1.0):** a picture of what happened, built from the causes listed in the run record. A call can have several causes, such as parallel tool results.
- **Graph API (v0.2.0):** a way to define in advance which agents and steps may run, and in what order.

The graph API is an optional layer over the same agents, journal and approvals. Simple agents never need it. Possible routes are declared up front, so a graph can be validated and drawn before it runs.

The graph API lives in `langbraid-core`, next to `Agent`, not in a separate module. A graph starts, pauses and resumes its agents' runs inside its own run, which needs the engine's internal types. It adds no dependencies. See the [graphs guide](../guides/graphs.md).

### 4.9 Polyglot architecture

The Java runtime is the only implementation of the agent loop, journal and resume rules. Other languages connect to it:

| Need | Approach |
|---|---|
| Write a tool in Python, Go or Rust | Expose it as an MCP tool, using that language's existing MCP library |
| Run, stream, resume or inspect an agent | Call the LangBraid server over HTTP through a small client |
| Read runs or graphs elsewhere | Use the published JSON formats |

Reimplementing the loop in each language would mean four versions of the crash-safety rules to keep identical. Embedding Java in each language would make installation and debugging harder. The cost of this choice is that other languages need a running Java server, and agents are defined in Java. Revisit that if Python developers need to define agents natively.

To keep this possible, run records, events and run graphs are language-neutral JSON from v0.1.0. They live in `spec/` with example files that every implementation tests against.

## 5. Pause, resume and crash safety

The journal is append-only and is the source of truth. Its format is internal, but versioned so stored runs survive upgrades. It records the run start, model responses, tool starts, tool results, approval requests, decisions and the final result. A run resumes from the journal, so earlier model calls are not repeated.

**One writer wins.** Each append states the sequence number it expects. If two workers resume the same run, one gets a conflict and stops. A tool's start is saved *before* it executes.

**Interrupted tools.** If a tool has a start but no result after a crash:

| Tool effect | On resume |
|---|---|
| `READ_ONLY` | Run again |
| `IDEMPOTENT` | Run again with the same idempotency key |
| `SIDE_EFFECT` (default) | Ask a person whether it happened. Never repeat automatically. |

LangBraid can't guarantee exactly-once effects in external systems. It guarantees that it won't *silently* repeat a `SIDE_EFFECT` tool.

**Approvals.** A decision can approve, reject with a reason, or replace the arguments. It records who decided and when, and applies to one tool call with its exact arguments. The application authenticates that person. It also decides when an old request has expired and submits a rejection.

**Changed agents.** The journal stores a fingerprint of the instructions, tools and output schema. Resuming with a different fingerprint fails unless the application allows it.

**v0.1.0 restriction:** an agent used as a tool can't itself contain tools that need approval. Nested runs can pause from v0.2.0.

## 6. Modules

Maven group ID and base Java package: `uk.appsthatmatter.langbraid`.

| Module | Contents | Release |
|---|---|---|
| `langbraid-core` | Agent, loop, contracts, schemas, events, run record, timeline, in-memory store. Graph API from v0.2.0. | v0.1.0 |
| `langbraid-test` | Scripted model, record/replay, contract tests | v0.1.0 |
| `langbraid-anthropic` | Claude through `com.anthropic:anthropic-java` | v0.1.0 |
| `langbraid-openai` | OpenAI through `com.openai:openai-java` | v0.1.0 |
| `langbraid-gemini` | Gemini through `com.google.genai:google-genai` | v0.1.0 |
| `langbraid-ollama` | Ollama's native HTTP API | v0.1.0 |
| `langbraid-huggingface` | Hugging Face's OpenAI-compatible router | v0.1.0 |
| `langbraid-postgres` | Postgres `RunStore` | v0.1.0 |
| `langbraid-otel` | OpenTelemetry traces and metrics | v0.1.0 |
| `langbraid-bom` | Matching versions of all modules | v0.1.0 |
| `langbraid-examples` | Runnable examples, in `examples/`; not published | v0.1.0 |
| `langbraid-mcp` | MCP tools, using the official Java SDK | v0.2.0 |
| `langbraid-server` | HTTP and streaming API for other languages | v0.2.0 |
| `langbraid-pgvector` | pgvector `Retriever` and a simple text and Markdown indexer | v0.1.2 plan |
| `langbraid-bench` | Benchmarks and load tests; not published | v0.1.2 plan |
| `clients/python` | Python client | v0.2.0 |
| `clients/go`, `clients/rust` | Go and Rust clients | After v0.2.0 |
| `langbraid-claude-code` | Optional local Claude Code runtime | Experimental, after v0.2.0 |
| `langbraid-spring-boot-starter` | Configuration for Spring Boot | Later |

The core depends only on SLF4J and Jackson 2, which is an implementation detail. The parent build pins one Jackson 2 version for every module, because the provider SDKs ask for different ones.

Provider notes:

- **Ollama** uses its native API because the [OpenAI-compatible one](https://docs.ollama.com/api/openai-compatibility) can't set the context size or `tool_choice`.
- **Gemini** uses its native API, which [Google recommends](https://aistudio.google.com/docs/openai) over its beta OpenAI-compatible endpoint.
- **Hugging Face** tool support varies by model and must be checked per model.

## 7. Claude subscription support

API keys are the standard way to use Claude. Using a Claude subscription was an original motivation, so it has a separate, optional path.

Claude Code is an agent with its own loop, not a model endpoint. `langbraid-claude-code` will therefore be a separate runtime, not a `ChatModel`. It starts the developer's own installed `claude` program, which handles its own sign-in.

- For a developer's own local use only, not for products serving other people. [Anthropic's rules](https://code.claude.com/docs/en/legal-and-compliance) direct those to API keys or a supported cloud provider.
- Never reads, stores or passes on subscription credentials.
- Built-in Claude Code tools are off by default. LangBraid tools are offered to it through MCP, so this work follows `langbraid-mcp`.
- LangBraid's journal, limits and resume guarantees do not cover Claude Code's inner loop. The documentation must say so.

**Before publishing this module, confirm with Anthropic that distributing it is allowed.** Nothing else depends on it.

## 8. Security

- Model output, tool results and retrieved text are untrusted. Prompt injection can't be fully prevented, so the main controls are giving agents few tools and requiring approval for consequential ones.
- Tools are `SIDE_EFFECT` unless declared otherwise. MCP tools always start that way, must be allow-listed, and can't lower their own rating.
- Tool arguments are validated before approval and again before execution.
- Journals contain prompts and tool data. Applications can supply encryption and decide when to delete them.
- Run records can contain the same data. Applications can redact them on export and control who can read them.
- Logs and telemetry exclude prompt and tool content by default. API keys never appear in journals, logs or errors.

## 9. Testing

| Level | What it covers | When |
|---|---|---|
| Unit | Loop, limits, schemas, approvals, using the scripted model | Every commit |
| Provider contract | Shared tests against recorded responses | Every commit |
| Live provider | The same tests against real APIs, with a spending cap | Nightly and before release |
| Crash | Stop the process around every journal write, then resume | Every commit for core; CI for Postgres |
| API compatibility | Public API compared with the last release | Every commit after v0.1.0 |

Recordings are scrubbed of credentials before they are saved. Application developers get the same scripted model and record/replay tools.

## 10. Releases

| Goal | v0.1.0 | v0.2.0 | Later |
|---|---|---|---|
| Agents | Single agents, agent-as-tool, approval | Nested approval, fallback, cost limits | Handoff and supervisor helpers |
| Streaming | In-process events | Over HTTP, with reconnect | |
| OpenTelemetry | Traces and metrics through any standard exporter | Tested collector setups, cross-language traces | |
| Run records | Export, timeline | Graph routes, nested approvals | Explainability as a separate offering |
| Agent graph | Run graph | Graph API | Visual editor, if needed |
| Polyglot | JSON formats in `spec/` | Server, Python client, tools in Python, Go and Rust | Go and Rust clients |

- [v0.1.0 plan](PLAN-v0.1.0.md): one dependable agent that can be observed
- [v0.2.0 plan](PLAN-v0.1.1.md): many agents, from any language
- [v0.1.2 plan](PLAN-v0.1.2.md): agent-native at scale: context, skills, MCP, retrieval and memory

After v0.2.0: Go and Rust clients, the Claude Code runtime if section 7 is cleared and the Spring Boot starter. Context compaction is planned in [PLAN-v0.1.2.md](PLAN-v0.1.2.md).

## 11. Main risks

| Risk | Response |
|---|---|
| LangChain4j, Spring AI and others already cover much of this | Compete on simplicity, crash safety and testing, not integration count |
| The shared model API hides or breaks provider features | Test with Claude and Ollama first; preserve provider-specific content |
| Provider SDKs change often | Isolate each in its module; run live tests nightly |
| Crash safety slows v0.1.0 | Keep it to single-agent runs; defer nested pauses |
| Polyglot support splits effort | One runtime; prove the protocol with Python before adding Go and Rust clients |
| Run records miss something that can't be recovered later | Test that known failures can be diagnosed from the record alone |
| Explainability distracts from the framework | Keep it separate; don't start it until the run record is stable and a user needs it |
| Scope grows | New features need a real use case and can't delay the current milestone |

## 12. Open decisions

The M0 decisions on JSON and provider SDKs are recorded in [M0-FINDINGS.md](M0-FINDINGS.md). The v0.2.0 M0 decisions on the server protocol, MCP and telemetry are recorded in [M0-FINDINGS-v0.2.0.md](M0-FINDINGS-v0.2.0.md).

| Decision | Recommendation | Due |
|---|---|---|
| OpenTelemetry names | Follow the current GenAI conventions inside `langbraid-otel` only, as they are still changing | v0.1.0 M4 |
| MCP revision | Start with 2026-07-28, through the Java SDK's `modern` client, and fall back to 2025-11-25. The Python, Go and Rust SDKs support both. Check before release whether the `modern` API has settled. | v0.2.0 |
| Server protocol | **Decided:** an HTTP API of our own. A2A was tried and could not resume a stream, deduplicate a retried start or return a run record. An A2A adapter may follow later. | Done in v0.2.0 M0 |
