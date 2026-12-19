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

## Setting up the SDK

`langbraid-otel-setup` is an optional helper that sets up the SDK to send OTLP over gRPC or HTTP:

```java
try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
        .serviceName("orders")
        .endpoint("https://collector.internal:4318")
        .protocol(OtlpTelemetry.Protocol.HTTP)
        .header("Authorization", "Bearer " + token)
        .trustedCertificates(Path.of("/etc/ssl/collector-ca.pem"))
        .sampleRatio(0.25)
        .build()) {
    Agent<String> agent = Agent.builder("writer")
            .model(model)
            .observer(telemetry.observer())
            .build();
}
```

**Configuration wins over code.** What the builder sets are defaults. The standard `OTEL_*` environment variables, and the matching `otel.*` system properties, take precedence. So operators can move telemetry to another endpoint, or add a second exporter with `OTEL_TRACES_EXPORTER=otlp,console`, without changing the application. Any other SDK setting can be passed with `property(...)`.

- `clientCertificate(key, certificate)` sets up mutual TLS.
- `alsoExportSpansTo(exporter)` adds any other `SpanExporter`.
- `sampleRatio` keeps a share of new traces, and follows the caller's choice for traces that come from another process.
- Closing the helper sends what is left.

## Collectors

The usual setup sends OTLP to an [OpenTelemetry Collector](https://opentelemetry.io/docs/collector/), whose configuration decides where it goes. [telemetry/](../../telemetry) has setups that CI tests:

- Jaeger
- Grafana Tempo with Prometheus
- Grafana Cloud
- one that removes prompt and tool content and sends to two destinations

Adding a backend that takes OTLP needs only Collector configuration. LangBraid has no exporter for any vendor.

## Across languages

One trace can follow a request through other processes:

| Hop | How the trace is passed on |
|---|---|
| Python client to server | The client sends `traceparent` if OpenTelemetry is installed. The server's `runContext` makes it the run's parent. |
| Agent to MCP tool | `McpServers.callMeta` adds the trace to each tool call's `_meta`, as the MCP specification describes. |

Each tool records its own spans only if it is instrumented.

```java
LangbraidServer.builder()
        .runContext((request, segment) ->
                TraceContext.extract(telemetry.openTelemetry(), request.headers()).wrap(segment))

McpServers.builder()
        .callMeta(() -> TraceContext.inject(telemetry.openTelemetry()))
```

[examples/telemetry](../../examples/telemetry) has a Python client and an instrumented Python MCP tool. `CrossLanguageTraceTest` checks that Jaeger shows them in one trace with the Java agent, each span under its caller.

A resumed run normally starts a new trace. When the request that resumes it, such as a client's decision, carries a trace, the resumed segment joins that trace instead, and is still linked to the earlier segments.

## Traces

| Span | Name | Parent |
|---|---|---|
| A run, or one segment of a resumed run | `invoke_agent <agent>` | The caller's current span, if any |
| A model call | `chat <model>` | The run |
| A tool call | `execute_tool <tool>` | The run |
| A nested agent | `invoke_agent <agent>` | The tool call that started it |

Attribute names follow the OpenTelemetry GenAI conventions, such as `gen_ai.request.model` and `gen_ai.usage.input_tokens`. Those conventions are still changing, so LangBraid may follow them in minor releases.

The tool call's span is current while the tool runs, so spans your own code creates inside a tool, such as HTTP or database calls, become its children.

**Paused runs.** A run that waits for approval ends its span. Resuming starts a new trace, linked to the previous one, so no span stays open for days. If the resuming request comes with a trace from another process, the segment joins that trace instead.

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
