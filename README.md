<p align="center">
  <img src="docs/static/logo/langbraid.png" alt="LangBraid logo: black, yellow and orange bands woven into a braid" width="140">
</p>

<h1 align="center">LangBraid</h1>

<p align="center">
  <strong>Agents in Java that pause, resume and explain themselves.</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21%2B-orange" alt="Java 21 or later">
  <img src="https://img.shields.io/badge/version-0.1.2--SNAPSHOT-yellow" alt="Version 0.1.2-SNAPSHOT">
  <a href="LICENSE"><img src="https://img.shields.io/badge/licence-Apache--2.0-blue" alt="Licence: Apache-2.0"></a>
</p>

LangBraid is a Java framework for building LLM agents that are easy to write, safe to pause and resume, and testable without calling a model.

- **Agents first.** An agent is a model, instructions, tools and an optional typed answer. Tools are plain functions, and other agents and graphs can be used as tools, including ones that pause for approval.
- **Graphs.** Combine agents and steps in a declared order, with routes, loops and parallel branches. A graph is checked when it is built, can be drawn, and pauses and resumes like an agent.
- **Durable runs.** Every run writes an append-only journal. A run can wait for a person to approve a tool call, survive a crash, and continue in another process without repeating earlier model calls or silently repeating side effects.
- **Conversations and context.** An agent can continue a conversation over many runs, keep each call within the model's context window, and load skills when it needs them.
- **Streaming.** Text, reasoning, tool and approval events are streamed as they happen, and output that turns out to be wrong is withdrawn explicitly.
- **Any language.** Tools from MCP servers written in Python, Go, Rust or anything else, and agents served to MCP hosts. An HTTP server and a Python client let other languages start, stream, approve and inspect runs.
- **Observable.** OpenTelemetry traces and metrics go to any exporter or Collector, and one trace can follow a request across languages. Each run can also be exported as a versioned JSON record, a readable timeline or a graph.
- **Testable.** A scripted model, record and replay, and shared contract tests let you test agents and providers offline.

> **Status:** early development. Version 0.1.1 is published to Maven Central. The next release, 0.1.2, is in development and adds conversations, context budgets, skills, serving agents over MCP, tool selection, and deletion of old runs. Code and stored runs from 0.1.0 and 0.1.1 work with it unchanged; see [compat/](compat/README.md). To move on to 0.1.2, see [Upgrading](docs/guides/upgrading.md).

**New here?** Start with the [quickstart](docs/guides/quickstart.md), then the other [guides](docs/guides/README.md).

## Why LangBraid

Model output is getting cheap; trusting it is not. Once agents do real work, the hard problems are around them: knowing what an agent saw and why it acted, stopping it safely, resuming it without repeating a side effect, and noticing when a new model version behaves differently.

LangBraid is built for that layer:

- **Evidence, not just features.** Every model call, tool call, approval, retry and limit is recorded in the journal and can be explained from the run record alone. That includes each skill loaded, large result saved and conversation summarised. Planned work applies the same rule to documents retrieved and memory used.
- **Side effects you can reason about.** Tools declare their effect, and resume rules follow from it, so a crash or a second process never silently repeats a payment, an email or a write.
- **No lock-in to one model platform.** Five providers, each through its own SDK or API, with their specific features kept, and fallback between them. Runs can be tested offline against scripted and recorded models.
- **No lock-in to one telemetry backend.** Standard OTLP, with tested Collector setups. Changing or adding a destination is configuration, not code.
- **Plain Java.** Records, virtual threads and JDBC, with a small core that has few dependencies.

LangBraid is an agent framework, not a data pipeline or an ETL engine. Vector databases, retrieval, memory and guardrails are planned for later releases.

## Architecture

LangBraid is a library you embed in your Java service, not a hosted platform. Your applications call it, directly or through the HTTP server. It calls the model providers and your tools, writes every step to a journal, and sends traces and metrics to OpenTelemetry.

<p align="center">
  <img src="docs/static/architecture.svg" alt="LangBraid architecture. Java applications embed LangBraid, other languages reach it over HTTP through langbraid-server, and MCP hosts reach it over MCP through McpServer. LangBraid asks people for approvals, calls Claude, OpenAI, Gemini, Ollama and Hugging Face through their own SDKs or APIs, and calls Java tools, other agents and MCP servers. It writes its journal to PostgreSQL or memory, sends OpenTelemetry traces to Jaeger, Tempo or any OTLP backend, and is tested with scripted and recorded models." width="100%">
</p>

Solid boxes work today. The dashed box, retrieval and memory, is planned.

## Requirements

- Java 21 or later
- Maven 3.9 or later
- Docker, to run the PostgreSQL tests (they are skipped without it)
- Optional: Python 3.10 or later for the Python client, and [uv](https://docs.astral.sh/uv/) for the cross-language tests

## Build

```sh
mvn install
```

This builds every module and runs the tests, including the provider contract tests, which replay recorded traffic and need no network or API keys.

To use LangBraid in your own build, import `langbraid-bom` and add the modules you need without versions.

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

### Fallback and cost limits

```java
ChatModel model = FallbackModel.of(
        ClaudeModel.builder("claude-opus-5-5").build(),
        OpenAiModel.builder("gpt-5.2").build());

Agent<String> agent = Agent.builder("support")
        .model(model)
        .prices(prices)
        .limits(Limits.defaults().withMaxCost("2.50"))
        .build();
```

`FallbackModel` moves to the next model only after a temporary failure with no output, so an answer never mixes two models. With prices, each model call reserves what it could cost before it starts, the run stops with `Limit.COST` before it would go over, and the run record shows each call's cost and the price used.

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

An agent or graph used as a tool can need approval too. Its pause pauses the caller, `PendingDecision.askedBy` names who asked, and resuming the caller passes each decision down to the run waiting for it.

### Conversations, context and skills

```java
Agent<String> support = Agent.builder("support")
        .model(model)
        .skills(Skills.fromDirectory(Path.of("skills")))
        .contentStore(contents)
        .compactor(Compactor.summarising())
        .store(store)
        .build();

support.run("And for sale items?", RunOptions.defaults().withConversation(id));
```

- A [conversation](docs/guides/conversations.md) has one run for each turn. Earlier turns are read from the run store and sent again.
- A [context budget](docs/guides/context.md) keeps each call within the model's window. Large tool results can be saved elsewhere and read in parts, and older messages replaced by a summary. Except with Ollama, set the model's `contextWindow` first.
- A [skill](docs/guides/skills.md) is a folder of instructions, and optionally tools, that the model loads when it needs it.

## Graphs

```java
Graph<Review> graph = Graph.builder("review", Review.class)
        .agent("write", writer, Review::prompt, Review::withDraft)
        .step("check", ToolEffect.READ_ONLY, review -> check(review))
        .start("write")
        .edge("write", "check")
        .route("check", review -> review.accepted() ? Graph.END : "write", "write", Graph.END)
        .maxSteps(10)
        .build();

Review done = graph.call(new Review("archiving", "", 0));
```

The state is an immutable record, and each step returns the next one. Routes list every target they can choose, and `build()` fails if a target is missing, a node can't be reached or a loop has no step limit. Parallel branches run on virtual threads and are combined by an explicit join. Steps declare a `ToolEffect` and follow the same resume rules as tools. A graph can be run, streamed, paused, resumed and used as a tool like an agent, and both its definition and a finished run can be drawn as Mermaid. See [Graphs](docs/guides/graphs.md).

## MCP tools

```java
try (McpServers mcp = McpServers.builder()
        .stdio("files", "uvx", "my-file-server")
        .http("tickets", URI.create("https://tickets.example.com/mcp"))
        .allow("tickets", "search_tickets", "close_ticket")
        .rate("tickets", "search_tickets", ToolEffect.READ_ONLY)
        .build()) {
    Agent<String> agent = Agent.builder("support")
            .model(model)
            .tools(mcp.tools("tickets"))
            .requireApproval("close_ticket")
            .build();
}
```

`langbraid-mcp` uses the official MCP Java SDK and speaks MCP `2026-07-28`, falling back to older revisions such as `2025-11-25`. Only allow-listed tools are offered. Every MCP tool is a `SIDE_EFFECT` unless the application rates it, whatever the server claims. If a tool's description or schema changes while a run is paused, the run won't resume without permission. [examples/mcp-tools](examples/mcp-tools) has tools in Python, Go and Rust that CI calls from a Java agent. `McpServer` works the other way round: it serves agents and graphs to MCP hosts over streamable HTTP. See [MCP](docs/guides/mcp.md).

## Server and Python client

```java
LangbraidServer server = LangbraidServer.builder()
        .graph(orders)
        .agent(support)
        .authenticator(Authenticator.bearer(tokens::userFor))
        .store(store)
        .bind("0.0.0.0", 8080)
        .start();
```

```python
from langbraid import Client

client = Client("https://agents.example.com", token=token)
run = client.start("orders", {"item": "tea", "draft": "", "notes": []}, idempotency_key="order-42")

stream = client.events(run["id"])
for event in stream:
    if event.type == "text_delta":
        print(event.data["text"], end="")

if stream.run["status"] == "awaiting_decision":
    client.approve(run["id"], stream.run["pending"][0]["callId"])
    client.wait(run["id"])

record = client.record(run["id"])
```

`langbraid-server` serves registered agents and graphs over HTTP. Clients can start, read, cancel and resume runs, stream events as server-sent events, decide on waiting calls, and read run records, timelines and run graphs. The agents always run in Java.

- A start with an `Idempotency-Key` runs once, even when retried after a restart.
- A stream that drops resumes from the last event ID without losing or repeating anything, and disconnecting never cancels a run.
- The server won't start without an authenticator unless it is bound to the local machine. By default only the user who started a run can see or act on it, and a decision is always recorded as made by the authenticated user.

The API is described in [spec/server.openapi.json](spec/server.openapi.json). The [Python client](clients/python) needs only the standard library and has sync, async and streaming use. See [Server](docs/guides/server.md).

## Telemetry

```java
Agent<String> agent = Agent.builder("forecaster")
        .model(model)
        .observer(OpenTelemetryObserver.create(openTelemetry))
        .build();
```

Each run is a span, with child spans for model calls, tool calls, graph steps and nested agents. A resumed run starts a new trace linked to the earlier one. Prompts and tool content are left out unless you call `withContent()`. A telemetry failure never fails a run.

`langbraid-otel-setup` has `OtlpTelemetry`, an optional helper that sets up OTLP over gRPC or HTTP with endpoint, headers, TLS and sampling. The standard `OTEL_*` variables take precedence over it. [telemetry/](telemetry/README.md) has tested Collector setups for Jaeger, Grafana Tempo with Prometheus, Grafana Cloud, and one that removes sensitive content and sends to two destinations.

Trace context passes through the server, the Python client and MCP tool calls, so one trace can run from a Python program through a Java agent to a tool in another language. See [Telemetry](docs/guides/telemetry.md).

## Run records

```java
RunRecord record = agent.runRecord(result.run());
String json = record.toJson();                       // versioned, documented JSON
String timeline = RunTimeline.render(record);        // readable text
String mermaid = RunGraph.of(record).toMermaid();    // what led to each call
```

Records show what was sent to the model, which tools it could use, what each tool received and returned, who approved or rejected each call, and every retry and limit. They also show the path through a graph and the state that chose each route, which agent or graph asked for each nested approval, each fallback and its reason, and the cost of each call. Fields can be redacted on export without affecting resume.

## Testing agents

```java
ScriptedModel model = ScriptedModel.of(
        ScriptedReply.toolCalls(ScriptedReply.toolCall("1", "weather", "{\"city\":\"Leeds\"}")),
        ScriptedReply.text("Sunny in Leeds"));
```

`langbraid-test` also provides:

- `RecordingModel` and `ReplayModel`, to record a real run once and replay it offline;
- `ChatModelContract`, shared tests for any model provider, which replay recorded HTTP traffic;
- `RunStoreContract`, shared tests for any run store, including crash tests that stop a run around every journal write and then resume it: plain agents, nested agents, a graph with a loop and parallel branches, and a graph used as a tool;
- `ContentStoreContract`, shared tests for any store of large tool results.

## Modules

| Module | Contents |
|---|---|
| `langbraid-core` | Agents, graphs, tools, the agent loop, journal, approvals, fallback, limits, conversations, context, skills, events and run records. Depends only on SLF4J and Jackson. |
| `langbraid-anthropic` | Claude, through the official Anthropic Java SDK |
| `langbraid-openai` | OpenAI, through the official OpenAI Java SDK and the Responses API |
| `langbraid-gemini` | Gemini, through the official Google Gen AI Java SDK |
| `langbraid-ollama` | Local models through Ollama's HTTP API |
| `langbraid-huggingface` | Hugging Face Inference Providers, through the router's OpenAI-compatible API |
| `langbraid-postgres` | PostgreSQL stores for runs and large tool results, using plain JDBC |
| `langbraid-otel` | OpenTelemetry traces and metrics, using only the OpenTelemetry API |
| `langbraid-otel-setup` | `OtlpTelemetry`, an optional helper to set up OTLP export |
| `langbraid-mcp` | Tools from MCP servers, and `McpServer`, which serves agents over MCP, through the official MCP Java SDK |
| `langbraid-server` | An HTTP API for agents and graphs, with server-sent event streams |
| `langbraid-test` | Scripted model, record and replay, and contract tests |
| `langbraid-bom` | Matching versions of every module, to import in your build |
| `examples` | Runnable examples, never published |
| `langbraid-bench` | [Benchmarks](langbraid-bench/README.md) with recorded results, never published |

Outside the Maven build:

| Folder | Contents |
|---|---|
| `clients/python` | The Python client for `langbraid-server` |
| `spec` | JSON Schemas, the OpenAPI description, and shared examples and tests for other languages |
| `telemetry` | Tested OpenTelemetry Collector setups |
| `compat` | Checks that code and stored runs from 0.1.0 and 0.1.1 still work |

## Examples

[examples/README.md](examples/README.md) explains how to run:

- the quickstart agent;
- the same streaming agent on all five providers;
- one native feature of each provider, such as Claude's and OpenAI's streamed reasoning, Gemini's thought signatures, Ollama's structured output and Hugging Face's choice of inference provider;
- a conversation, a log that is larger than the context, skills, and an agent served over MCP, all without a model provider;
- an approval that survives `kill -9` and finishes in a new process;
- a graph with parallel branches, a loop and an approval, drawn before and after it runs;
- telemetry sent over OTLP to an OpenTelemetry Collector.

[examples/mcp-tools](examples/mcp-tools) has MCP tools in Python, Go and Rust, and [examples/telemetry](examples/telemetry) has a Python client and MCP tool that share one trace with a Java agent.

For Claude, sign in with `ant auth login` or set `ANTHROPIC_API_KEY`. Set `OPENAI_API_KEY` for OpenAI, `GEMINI_API_KEY` for Gemini and `HF_TOKEN` for Hugging Face. For Ollama, set `OLLAMA_URL` if it isn't at `http://localhost:11434`.

## Formats for other languages

`spec/` holds JSON Schemas for run records, run events, run graphs and graph definitions, so tools in Python, Go, Rust or other languages can read LangBraid runs without Java. It also has the server's OpenAPI description, stream examples that every client must read correctly (including interrupted streams and unknown event types), and a Python test that explains failed runs from their records alone. The schemas of earlier releases are kept in `spec/compat`, and new records are checked against them.

## Guides

- [Quickstart](docs/guides/quickstart.md), [Providers](docs/guides/providers.md), [Streaming](docs/guides/streaming.md), [Graphs](docs/guides/graphs.md)
- [Conversations](docs/guides/conversations.md), [Context](docs/guides/context.md), [Skills](docs/guides/skills.md), [Tool selection](docs/guides/tool-selection.md), [Limits and resilience](docs/guides/limits.md)
- [Telemetry](docs/guides/telemetry.md), [MCP](docs/guides/mcp.md), [Server](docs/guides/server.md), [Plugins](docs/guides/plugins.md)
- [Deleting old data](docs/guides/retention.md), [Upgrading from 0.1.1](docs/guides/upgrading.md)
- [Releasing](docs/guides/releasing.md), for maintainers

## Contributing

Contributions are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) explains how to build and test LangBraid, the rules the code follows, and how to add a provider.

## Licence

[Apache License, Version 2.0](LICENSE)
