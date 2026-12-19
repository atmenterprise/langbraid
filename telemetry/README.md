# Collector setups

Tested [OpenTelemetry Collector](https://opentelemetry.io/docs/collector/) setups for LangBraid's traces and metrics. The application sends OTLP to the Collector, and the Collector's configuration decides where it goes. Changing or adding a destination never needs the application to change or restart.

| Setup | Sends | Tested in CI |
|---|---|---|
| [jaeger](jaeger) | Traces to Jaeger | Yes: a run over gRPC, and one trace from a Python client through a Java agent to a Python MCP tool |
| [tempo-prometheus](tempo-prometheus) | Traces to Grafana Tempo, metrics to Prometheus | Yes: a run over HTTP, its trace and two of its metrics |
| [redact-two-destinations](redact-two-destinations) | Traces to Jaeger and Tempo, without prompt and tool content or values that look like card numbers or API keys | Yes: both destinations get the trace, without the content |
| [grafana-cloud](grafana-cloud) | Traces and metrics to Grafana Cloud | Configuration validated only; not yet tried against a Grafana Cloud account |

Each folder has a `compose.yaml`. The Collector takes OTLP on `localhost:4317` (gRPC) and `localhost:4318` (HTTP):

```sh
docker compose -f telemetry/jaeger/compose.yaml up -d
# Jaeger: http://localhost:16686
```

Then point the application at it, for example with `OtlpTelemetry` from `langbraid-otel-setup`:

```java
OtlpTelemetry telemetry = OtlpTelemetry.builder()
        .serviceName("orders")
        .endpoint("http://localhost:4318")
        .protocol(OtlpTelemetry.Protocol.HTTP)
        .build();
```

or with the standard variables, which take precedence over the code:

```sh
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4318 OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
```

## Testing a setup

`CollectorSetupTest` sends a run through a running setup and reads it back from the backends:

```sh
docker compose -f telemetry/tempo-prometheus/compose.yaml up -d
LANGBRAID_COLLECTOR_SETUP=tempo-prometheus mvn -pl langbraid-otel-setup -am verify \
    -Dtest='CollectorSetupTest,CrossLanguageTraceTest' -Dsurefire.failIfNoSpecifiedTests=false
```

With the `jaeger` setup, `CrossLanguageTraceTest` also runs `examples/telemetry`. It needs [uv](https://docs.astral.sh/uv/).

## Versions

Collector contrib 0.167.0, Jaeger 2.23.0, Tempo 3.0.0 and Prometheus 3.17.0. The Collector's `otlp_grpc` and `otlp_http` exporters were called `otlp` and `otlphttp` in older releases.

Tempo is configured to keep traces on local disk, in one process. That is for trying things out, not for production.
