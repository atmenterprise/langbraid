// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel.setup;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import uk.appsthatmatter.langbraid.otel.OpenTelemetryObserver;

/**
 * Sets up the OpenTelemetry SDK to send traces and metrics over OTLP, usually to an
 * OpenTelemetry Collector, which sends them on to one or more backends.
 *
 * <pre>{@code
 * try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
 *         .serviceName("orders")
 *         .endpoint("http://collector:4318")
 *         .protocol(OtlpTelemetry.Protocol.HTTP)
 *         .build()) {
 *     Agent<String> agent = Agent.builder("writer")
 *             .model(model)
 *             .observer(telemetry.observer())
 *             .build();
 * }
 * }</pre>
 *
 * <p><b>Configuration wins.</b> What the builder sets are defaults. The standard
 * {@code OTEL_*} environment variables, and the matching {@code otel.*} system properties, take
 * precedence, so where telemetry goes can be changed without changing code. For example,
 * {@code OTEL_EXPORTER_OTLP_ENDPOINT} moves it to another collector, and
 * {@code OTEL_TRACES_EXPORTER=otlp,console} adds a second exporter. Any setting of the
 * <a href="https://opentelemetry.io/docs/languages/java/configuration/">SDK's
 * configuration</a> can be given with {@link Builder#property}.
 *
 * <p>Logs are not exported unless configured. Closing sends what is left, and stops the SDK.
 */
public final class OtlpTelemetry implements AutoCloseable {

    /** How OTLP is sent. */
    public enum Protocol {
        /** gRPC, usually to port 4317. */
        GRPC("grpc"),
        /** Protobuf over HTTP, usually to port 4318. Some hosted backends take only this. */
        HTTP("http/protobuf");

        private final String value;

        Protocol(String value) {
            this.value = value;
        }
    }

    private final OpenTelemetrySdk sdk;

    private OtlpTelemetry(OpenTelemetrySdk sdk) {
        this.sdk = sdk;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The SDK, for the application's own spans and metrics. */
    public OpenTelemetry openTelemetry() {
        return sdk;
    }

    /** Reports runs to this SDK, without prompt and tool content. */
    public OpenTelemetryObserver observer() {
        return OpenTelemetryObserver.create(sdk);
    }

    /** Sends what has been recorded so far, waiting up to {@code timeout}. */
    public void flush(Duration timeout) {
        long millis = timeout.toMillis();
        sdk.getSdkTracerProvider().forceFlush().join(millis, TimeUnit.MILLISECONDS);
        sdk.getSdkMeterProvider().forceFlush().join(millis, TimeUnit.MILLISECONDS);
    }

    /** Sends what is left and stops. */
    @Override
    public void close() {
        flush(Duration.ofSeconds(10));
        sdk.shutdown().join(10, TimeUnit.SECONDS);
    }

    public static final class Builder {

        private final Map<String, String> properties = new LinkedHashMap<>();
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final List<SpanExporter> extraExporters = new ArrayList<>();

        private Builder() {
            properties.put("otel.traces.exporter", "otlp");
            properties.put("otel.metrics.exporter", "otlp");
            properties.put("otel.logs.exporter", "none");
        }

        /** The service's name in traces and metrics. */
        public Builder serviceName(String value) {
            return property("otel.service.name", value);
        }

        /**
         * Where to send traces and metrics, such as {@code http://localhost:4318}. For HTTP,
         * {@code /v1/traces} and {@code /v1/metrics} are added.
         */
        public Builder endpoint(String value) {
            return property("otel.exporter.otlp.endpoint", value);
        }

        /** gRPC unless set. */
        public Builder protocol(Protocol value) {
            return property("otel.exporter.otlp.protocol",
                    Objects.requireNonNull(value, "protocol").value);
        }

        /** A header to send with every export, such as an API key. */
        public Builder header(String name, String value) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
            if (name.isBlank() || name.contains("=") || name.contains(",")) {
                throw new IllegalArgumentException("Not a header name: " + name);
            }
            headers.put(name, value);
            return this;
        }

        /** Trusts the server certificates in this PEM file, for TLS to a private CA. */
        public Builder trustedCertificates(Path pem) {
            return property("otel.exporter.otlp.certificate", pem.toString());
        }

        /** Authenticates with a client certificate, for mutual TLS. Both files are PEM. */
        public Builder clientCertificate(Path privateKey, Path certificate) {
            property("otel.exporter.otlp.client.key", privateKey.toString());
            return property("otel.exporter.otlp.client.certificate", certificate.toString());
        }

        /**
         * Keeps this share of new traces, from 0 to 1, and follows the caller's choice for
         * traces that come from elsewhere. All are kept unless set.
         */
        public Builder sampleRatio(double ratio) {
            if (!(ratio >= 0 && ratio <= 1)) {
                throw new IllegalArgumentException("The ratio is from 0 to 1: " + ratio);
            }
            property("otel.traces.sampler", "parentbased_traceidratio");
            return property("otel.traces.sampler.arg", Double.toString(ratio));
        }

        /** How often metrics are sent. 60 seconds unless set. */
        public Builder metricInterval(Duration value) {
            if (!value.isPositive()) {
                throw new IllegalArgumentException("The interval must be positive");
            }
            return property("otel.metric.export.interval", Long.toString(value.toMillis()));
        }

        /** Also sends spans to this exporter, as well as over OTLP. */
        public Builder alsoExportSpansTo(SpanExporter exporter) {
            extraExporters.add(Objects.requireNonNull(exporter, "exporter"));
            return this;
        }

        /**
         * Sets any SDK setting by its system property name, such as
         * {@code otel.resource.attributes}. Environment variables and system properties still
         * take precedence.
         */
        public Builder property(String name, String value) {
            Objects.requireNonNull(name, "name");
            if (!name.toLowerCase(Locale.ROOT).startsWith("otel.")) {
                throw new IllegalArgumentException("Not an OpenTelemetry setting: " + name);
            }
            properties.put(name, Objects.requireNonNull(value, "value"));
            return this;
        }

        /**
         * Starts the SDK. It is not made the global OpenTelemetry; pass it to what needs it.
         *
         * @throws io.opentelemetry.sdk.autoconfigure.spi.ConfigurationException if the
         *     settings are not valid
         */
        public OtlpTelemetry build() {
            Map<String, String> defaults = new LinkedHashMap<>(properties);
            if (!headers.isEmpty()) {
                // The SDK decodes each value, so commas and equals signs in them are safe.
                defaults.put("otel.exporter.otlp.headers", headers.entrySet().stream()
                        .map(header -> header.getKey() + "="
                                + URLEncoder.encode(header.getValue(), StandardCharsets.UTF_8))
                        .collect(Collectors.joining(",")));
            }
            List<SpanExporter> extra = List.copyOf(extraExporters);
            OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
                    .addPropertiesSupplier(() -> defaults)
                    .addTracerProviderCustomizer((tracers, config) -> {
                        extra.forEach(exporter ->
                                tracers.addSpanProcessor(BatchSpanProcessor.builder(exporter)
                                        .build()));
                        return tracers;
                    })
                    .disableShutdownHook()
                    .build()
                    .getOpenTelemetrySdk();
            return new OtlpTelemetry(sdk);
        }
    }
}
