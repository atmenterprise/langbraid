# Examples

Runnable examples, which replace the M0 spikes. They are built with the project but never published.

Each topic has its own package under `uk.appsthatmatter.langbraid.examples`:

| Package | Examples |
| --- | --- |
| `quickstart` | `QuickstartExample` |
| `streaming` | `StreamingExample` |
| `approval` | `ApprovalExample` |
| `graph` | `GraphExample` |
| `conversation` | `ConversationExample` |
| `context` | `ContextExample` |
| `skills` | `SkillsExample`, with the skills in [skills](skills) |
| `mcp` | `McpServerExample` |
| `telemetry` | `TelemetryExample` |
| `providers` | One example of a native feature for each provider |
| `support` | `Models`, which picks the model from the command line for every example |

From the repository root, build once:

```sh
mvn -q install -DskipTests
```

## Quickstart

`QuickstartExample` is the code in the [quickstart guide](../docs/guides/quickstart.md): one tool, a streamed answer and the run's timeline.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.quickstart.QuickstartExample -Dexec.args="ollama"
```

## The same agent on every provider

`StreamingExample` streams an agent that needs two tools, then prints the run's timeline. Only the model changes. The first argument is `claude`, `openai`, `gemini`, `ollama` or `huggingface`, optionally followed by a model:

```sh
# Ollama, with a model that supports tools. OLLAMA_URL overrides http://localhost:11434.
ollama pull qwen3:1.7b
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.streaming.StreamingExample -Dexec.args="ollama qwen3:1.7b"

# Claude, after `ant auth login` or with ANTHROPIC_API_KEY set. This makes a few billed calls.
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.streaming.StreamingExample -Dexec.args="claude"

# OpenAI with OPENAI_API_KEY, Gemini with GEMINI_API_KEY, Hugging Face with HF_TOKEN. All make billed calls.
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.streaming.StreamingExample -Dexec.args="openai gpt-5.2"
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.streaming.StreamingExample -Dexec.args="gemini gemini-3-flash-preview"
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.streaming.StreamingExample -Dexec.args="huggingface openai/gpt-oss-120b"
```

## A graph

`GraphExample` is the graph in the [graphs guide](../docs/guides/graphs.md) at full length: two branches gather notes at the same time, an agent writes a draft until it is short enough, and publishing waits for approval. It prints the graph as Mermaid before it runs, and again with the run drawn on top.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.graph.GraphExample -Dexec.args="ollama"
```

## Without a model provider

The next four examples use a scripted model unless you name a provider, so they run offline and cost nothing. Their tests run them too. With a provider, for example `-Dexec.args="ollama"`, the model decides what to do, so a run can differ from the description.

### A conversation

`ConversationExample` is the code in the [conversations guide](../docs/guides/conversations.md): a follow-up question, a turn that waits for approval and is given up, a user who is refused, and deletion.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.conversation.ConversationExample
```

### A log that is larger than the context

`ContextExample` reads a 50 KB log with a budget of about 5,300 tokens, as in the [context guide](../docs/guides/context.md). The log is saved in a file, the model reads it in parts, and older parts are replaced by a summary. It prints the run's timeline, then deletes the run and the file.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.context.ContextExample
```

Of the providers, only `ollama` works here. The others need their model's `contextWindow`, which the command line can't set.

### Skills

`SkillsExample` loads the skill in [skills/refunds](skills/refunds/SKILL.md), reads its policy, and then has its tool, which waits for approval. See the [skills guide](../docs/guides/skills.md). With a provider, it approves the refund without asking you: the tool only returns a text.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.skills.SkillsExample
```

### An agent served over MCP

`McpServerExample` serves an agent over [MCP](../docs/guides/mcp.md#offering-agents-to-mcp-hosts), and calls it from a second agent that plays the host. The approval passes through the host, which asks its own user first. Here the example answers for the user.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.mcp.McpServerExample

# Only serve, on http://127.0.0.1:8081/mcp, for a host of your own:
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.mcp.McpServerExample -Dexec.args="serve ollama"
```

## One feature of each provider

| Example | Shows |
|---|---|
| `ClaudeReasoningExample` | Claude streams a summary of its reasoning, at the effort you choose |
| `OllamaStructuredOutputExample` | Ollama's `format` field makes a local model's answer follow the output record's schema |
| `OpenAiReasoningExample` | OpenAI streams reasoning summaries, and carries encrypted reasoning between calls without storing anything at OpenAI |
| `GeminiThinkingExample` | Gemini streams thought summaries at the thinking level you choose, and gets its thought signatures back |
| `HuggingFaceProviderExample` | Hugging Face serves an open model through the inference provider or policy you choose (default `fastest`) |

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.providers.ClaudeReasoningExample
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.providers.OllamaStructuredOutputExample
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.providers.OpenAiReasoningExample
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.providers.GeminiThinkingExample
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.providers.HuggingFaceProviderExample -Dexec.args="cerebras"
```

## Approval that survives a restart

`ApprovalExample` asks before it saves a note. The paused run is kept in PostgreSQL, so you can stop the process while it waits and finish the run from another one:

```sh
docker run -d --name langbraid-example-postgres -e POSTGRES_PASSWORD=example -p 127.0.0.1:55432:5432 postgres:17-alpine
export LANGBRAID_POSTGRES_URL='jdbc:postgresql://127.0.0.1:55432/postgres?user=postgres&password=example'

mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.approval.ApprovalExample -Dexec.args="ollama"
# Stop it at the prompt (even with kill -9), then:
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.approval.ApprovalExample -Dexec.args="ollama --resume <run ID>"
```

## Telemetry through an OpenTelemetry Collector

`TelemetryExample` sends traces and metrics over OTLP, configured by the standard `OTEL_*` environment variables (by default to `http://localhost:4318`). It prints the run's timeline and a Mermaid run graph, and the trace ID in the timeline matches the one the collector shows.

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.telemetry.TelemetryExample -Dexec.args="ollama"
```

Any collector that accepts OTLP over HTTP works, for example `otel/opentelemetry-collector` with the `debug` exporter. If the collector is down, the run is unaffected and export errors are only logged.
