# Telemetry

`langbraid-otel` reports runs to OpenTelemetry. It depends only on the OpenTelemetry API: your application configures the SDK and exporters, so any collector or backend that accepts OpenTelemetry works.

```java
OpenTelemetry openTelemetry = AutoConfiguredOpenTelemetrySdk.initialize().getOpenTelemetrySdk();

Agent<String> agent = Agent.builder("writer")
        .model(model)
        .observer(OpenTelemetryObserver.create(openTelemetry))
        .build();
```

`AutoConfiguredOpenTelemetrySdk` reads the standard `OTEL_*` environment variables, for example `OTEL_EXPORTER_OTLP_ENDPOINT` and `OTEL_SERVICE_NAME`. Any other way of building an `OpenTelemetry` works too.

## Traces

| Span | Name | Parent |
|---|---|---|
| A run, or one segment of a resumed run | `invoke_agent <agent>` | The caller's current span, if any |
| A model call | `chat <model>` | The run |
| A tool call | `execute_tool <tool>` | The run |
| A nested agent | `invoke_agent <agent>` | The tool call that started it |

Attribute names follow the OpenTelemetry GenAI conventions, such as `gen_ai.request.model` and `gen_ai.usage.input_tokens`. Those conventions are still changing, so LangBraid may follow them in minor releases.

The tool call's span is current while the tool runs, so spans your own code creates inside a tool, such as HTTP or database calls, become its children.

**Paused runs.** A run that waits for approval ends its span. Resuming starts a new trace, linked to the previous one, so no span stays open for days.

## Metrics

| Metric | Unit | What it measures |
|---|---|---|
| `gen_ai.client.operation.duration` | s | Model calls |
| `gen_ai.client.token.usage` | {token} | Input and output tokens per model call |
| `langbraid.model.time_to_first_output` | s | Time to the first streamed output |
| `langbraid.run.duration` | s | Run segments, by agent and outcome |
| `langbraid.tool.duration` | s | Tool calls, by tool and outcome |

Metrics never use run IDs or user input as attributes, so their number of time series stays small.

## Prompt and tool content

Content is left out by default, because traces are often kept and shared more widely than the data they describe. To include prompts, answers, tool arguments and results:

```java
OpenTelemetryObserver.create(openTelemetry).withContent()
```

## From a trace to a run record

Each run segment's trace ID is saved in the journal. The run record lists them as `traceIds`, and `RunTimeline` prints them, so you can go from a slow trace in your backend to the run record that explains it, and back.

## If telemetry fails

A telemetry failure never fails or slows a run. Observer exceptions are logged and ignored, and exporting is done by the OpenTelemetry SDK in the background. If the collector is down, the SDK logs export errors and the run carries on.

## Your own observer

`OpenTelemetryObserver` is one implementation of `RunObserver`. See [Plugins](plugins.md#observe-runs) to write another.

To run a collector locally and see a trace, follow `TelemetryExample` in [examples/README.md](../../examples/README.md#telemetry-through-an-opentelemetry-collector).
