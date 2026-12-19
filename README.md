<p align="center">
  <img src="docs/static/logo/langbraid.png" alt="LangBraid logo: black, yellow and orange bands woven into a braid" width="140">
</p>

<h1 align="center">LangBraid</h1>

<p align="center">
  <strong>Agents in Java that pause, resume and explain themselves.</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21%2B-orange" alt="Java 21 or later">
  <img src="https://img.shields.io/badge/version-0.1.0-green" alt="Version 0.1.0">
  <a href="LICENSE"><img src="https://img.shields.io/badge/licence-Apache--2.0-blue" alt="Licence: Apache-2.0"></a>
</p>

LangBraid is a Java framework for building LLM agents that are easy to write, safe to pause and resume, and testable without calling a model.

- **Agents first.** An agent is a model, instructions, tools and an optional typed answer. Tools are plain functions, and other agents can be used as tools.
- **Durable runs.** Every run writes an append-only journal. A run can wait for a person to approve a tool call, survive a crash, and continue in another process without repeating earlier model calls or silently repeating side effects.
- **Streaming.** Text, reasoning, tool and approval events are streamed as they happen, and output that turns out to be wrong is withdrawn explicitly.
- **Observable.** OpenTelemetry traces and metrics go to any standard exporter or collector. Each run can also be exported as a versioned JSON record, a readable timeline or a graph.
- **Testable.** A scripted model, record and replay, and shared contract tests let you test agents and providers offline.

> **Status:** early development, version 0.1.0. Published to Maven Central.

**New here?** Start with the [quickstart](docs/guides/quickstart.md), then the other [guides](docs/guides/README.md): providers, streaming, telemetry and plugins.

## Why LangBraid

Model output is getting cheap; trusting it is not. Once agents do real work, the hard problems are around them: knowing what an agent saw and why it acted, stopping it safely, resuming it without repeating a side effect, and noticing when a new model version behaves differently.

LangBraid is built for that layer:

- **Evidence, not just features.** Every model call, tool call, approval, retry and limit is recorded in the journal and can be explained from the run record alone. Planned work applies the same rule to context: each skill loaded, document retrieved, memory used and conversation compacted will be recorded too.
- **Side effects you can reason about.** Tools declare their effect, and resume rules follow from it, so a crash or a second process never silently repeats a payment, an email or a write.
- **No lock-in to one model platform.** Five providers, each through its own SDK or API, with their specific features kept. Runs can be tested offline against scripted and recorded models.
- **Plain Java.** Records, virtual threads and JDBC, with a small core that has few dependencies.

LangBraid is an agent framework. It is not a data pipeline, an ETL engine or a catalogue of integrations. Planned work on context budgets, compaction, skills, MCP, retrieval and memory is described in [the v0.1.2 plan](docs/design/PLAN-v0.1.2.md).

## Requirements

- Java 21 or later
- Maven 3.9 or later
- Docker, to run the PostgreSQL tests (they are skipped without it)

## Build

```sh
mvn install
```

This builds every module and runs the tests, including the provider contract tests, which replay recorded traffic and need no network or API keys.

## A first agent

```java
record City(String city) {}

Tool weather = Tools.of("weather", "Today's weather in a city.", City.class,
        ToolEffect.READ_ONLY, (in, ctx) -> "Sunny in " + in.city());

Agent<String> agent = Agent.builder("forecaster")
        .model(OllamaModel.builder("qwen3:1.7b").build())
        .instructions("Use the tools. Answer in one sentence.")
        .tools(weather)
        .build();

String answer = agent.call("What is the weather in Leeds?");
```

Changing providers means changing only the model, for example to `ClaudeModel.builder("claude-opus-5-5").build()`, `OpenAiModel.builder("gpt-5.2").build()`, `GeminiModel.builder("gemini-3-flash-preview").build()` or `HuggingFaceModel.builder("openai/gpt-oss-120b").build()`. See [Providers](docs/guides/providers.md).

### Typed answers

```java
record Airport(String code, String city, int runways) {}

Agent<Airport> agent = Agent.builder("airports")
        .model(model)
        .output(Airport.class)
        .build();

Airport airport = agent.call("Describe Leeds Bradford Airport.");
```

The answer is checked against the record's schema. Models with structured output use it natively; others submit the answer through a tool.

### Streaming

```java
RunResult<String> result = agent.run("What is the weather in Leeds?", event -> {
    switch (event) {
        case RunEvent.TextDelta text -> System.out.print(text.text());
        case RunEvent.AttemptDiscarded discarded -> clear(discarded.callId());
        case RunEvent.ToolStarted tool -> System.out.println("> " + tool.toolName());
        default -> { }
    }
});
```

New event types may be added, so always keep a `default` branch.

### Approval, pause and resume

```java
Agent<String> writer = Agent.builder("writer")
        .model(model)
        .tools(saveNote)
        .requireApproval("save_note")
        .store(new PostgresRunStore(dataSource))
        .build();

switch (writer.run("Write a note about archiving and save it")) {
    case RunResult.Completed<String> done -> show(done.output());
    case RunResult.AwaitingDecision<String> waiting -> askSomeone(waiting.pending());
    case RunResult.LimitReached<String> stopped -> show(stopped.limit());
    case RunResult.Cancelled<String> cancelled -> show("Cancelled");
}

// Later, possibly in another process:
writer.resume(runId, List.of(pending.approve("ann")));
```

A person can approve a call, reject it with a reason that the model sees, or replace its arguments. After a crash, `writer.resume(runId)` continues the run:

- a tool that was running is run again only if it is `READ_ONLY` or `IDEMPOTENT`, with the same idempotency key;
- a `SIDE_EFFECT` tool is never repeated automatically, and a person is asked whether it took effect;
- if two processes resume the same run, one wins and the other gets a `ConflictException`.

### Telemetry

```java
Agent<String> agent = Agent.builder("forecaster")
        .model(model)
        .observer(OpenTelemetryObserver.create(openTelemetry))
        .build();
```

Each run is a span, with child spans for model calls, tool calls and nested agents. A resumed run starts a new trace linked to the earlier one. Prompts and tool content are left out unless you call `withContent()`. A telemetry failure never fails a run.

### Run records

```java
RunRecord record = agent.runRecord(result.run());
String json = record.toJson();                       // versioned, documented JSON
String timeline = RunTimeline.render(record);        // readable text
String mermaid = RunGraph.of(record).toMermaid();    // what led to each call
```

Records show what was sent to the model, which tools it could use, what each tool received and returned, who approved or rejected each call, and every retry and limit. Fields can be redacted on export without affecting resume.

## Testing agents

```java
ScriptedModel model = ScriptedModel.of(
        ScriptedReply.toolCalls(ScriptedReply.toolCall("1", "weather", "{\"city\":\"Leeds\"}")),
        ScriptedReply.text("Sunny in Leeds"));
```

`langbraid-test` also provides:

- `RecordingModel` and `ReplayModel`, to record a real run once and replay it offline;
- `ChatModelContract`, shared tests for any model provider, which replay recorded HTTP traffic;
- `RunStoreContract`, shared tests for any run store, including crash tests that stop a run around every journal write and then resume it.

## Modules

| Module | Contents |
|---|---|
| `langbraid-core` | Agents, tools, the agent loop, journal, approvals, events and run records. Depends only on SLF4J and Jackson. |
| `langbraid-anthropic` | Claude, through the official Anthropic Java SDK |
| `langbraid-openai` | OpenAI, through the official OpenAI Java SDK and the Responses API |
| `langbraid-gemini` | Gemini, through the official Google Gen AI Java SDK |
| `langbraid-ollama` | Local models through Ollama's HTTP API |
| `langbraid-huggingface` | Hugging Face Inference Providers, through the router's OpenAI-compatible API |
| `langbraid-postgres` | A PostgreSQL run store, using plain JDBC |
| `langbraid-otel` | OpenTelemetry traces and metrics |
| `langbraid-test` | Scripted model, record and replay, and contract tests |
| `langbraid-bom` | Matching versions of every module, to import in your build |
| `examples` | Runnable examples, never published |

## Examples

[examples/README.md](examples/README.md) explains how to run:

- the quickstart agent;
- the same streaming agent on all five providers;
- one native feature of each provider, such as Claude's and OpenAI's streamed reasoning, Gemini's thought signatures, Ollama's structured output and Hugging Face's choice of inference provider;
- an approval that survives `kill -9` and finishes in a new process;
- telemetry sent over OTLP to an OpenTelemetry Collector.

For Claude, sign in with `ant auth login` or set `ANTHROPIC_API_KEY`. Set `OPENAI_API_KEY` for OpenAI, `GEMINI_API_KEY` for Gemini and `HF_TOKEN` for Hugging Face. For Ollama, set `OLLAMA_URL` if it isn't at `http://localhost:11434`.

## Formats for other languages

`spec/` holds JSON Schemas for run records, run events and run graphs, so tools in Python, Go, Rust or other languages can read LangBraid runs without Java.

## Guides

- [Quickstart](docs/guides/quickstart.md), [Providers](docs/guides/providers.md), [Streaming](docs/guides/streaming.md), [Telemetry](docs/guides/telemetry.md), [Plugins](docs/guides/plugins.md)
- [Releasing](docs/guides/releasing.md), for maintainers

## Contributing

Contributions are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) explains how to build and test LangBraid, the rules the code follows, and how to add a provider.

## Licence

[Apache License, Version 2.0](LICENSE)
