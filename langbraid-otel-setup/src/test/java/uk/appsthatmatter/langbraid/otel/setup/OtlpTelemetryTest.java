// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel.setup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.otel.TraceContext;
import uk.appsthatmatter.langbraid.server.LangbraidServer;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

class OtlpTelemetryTest {

    @Test
    void sendsTracesAndMetricsOverHttpWithTheHeadersGiven() throws Exception {
        try (OtlpReceiver receiver = new OtlpReceiver()) {
            try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
                    .serviceName("writer")
                    .endpoint(receiver.endpoint())
                    .protocol(OtlpTelemetry.Protocol.HTTP)
                    .header("Authorization", "Basic a2V5=,with comma")
                    .build()) {
                run(telemetry);
            }

            assertEquals(List.of("/v1/metrics", "/v1/traces"), receiver.paths());
            assertTrue(receiver.exports.stream().allMatch(export ->
                    "Basic a2V5=,with comma".equals(export.authorization())),
                    receiver.exports.toString());
        }
    }

    @Test
    void configurationWinsOverTheBuilder() throws Exception {
        try (OtlpReceiver coded = new OtlpReceiver(); OtlpReceiver configured = new OtlpReceiver()) {
            System.setProperty("otel.exporter.otlp.endpoint", configured.endpoint());
            try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
                    .endpoint(coded.endpoint())
                    .protocol(OtlpTelemetry.Protocol.HTTP)
                    .build()) {
                run(telemetry);
            } finally {
                System.clearProperty("otel.exporter.otlp.endpoint");
            }

            assertTrue(coded.exports.isEmpty());
            assertEquals(List.of("/v1/metrics", "/v1/traces"), configured.paths());
        }
    }

    @Test
    void keepsNoNewTracesAtARatioOfZero() throws Exception {
        try (OtlpReceiver receiver = new OtlpReceiver()) {
            try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
                    .endpoint(receiver.endpoint())
                    .protocol(OtlpTelemetry.Protocol.HTTP)
                    .sampleRatio(0)
                    .build()) {
                run(telemetry);
            }

            assertEquals(List.of("/v1/metrics"), receiver.paths(), "metrics are not sampled");
        }
    }

    @Test
    void refusesSettingsThatAreNotOpenTelemetrys() {
        OtlpTelemetry.Builder builder = OtlpTelemetry.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.property("db.url", "x"));
        assertThrows(IllegalArgumentException.class, () -> builder.sampleRatio(1.5));
        assertThrows(IllegalArgumentException.class, () -> builder.header("a=b", "x"));
    }

    @Test
    void aServerRunsEachRunInTheTraceOfTheClientThatStartedIt() throws Exception {
        InMemorySpanExporter spans = InMemorySpanExporter.create();
        SpanData run;
        String traceId = "0af7651916cd43dd8448eb211c80319c";
        String clientSpan = "b7ad6b7169203331";
        try (OtlpReceiver receiver = new OtlpReceiver();
                OtlpTelemetry telemetry = OtlpTelemetry.builder()
                        .endpoint(receiver.endpoint())
                        .protocol(OtlpTelemetry.Protocol.HTTP)
                        .alsoExportSpansTo(spans)
                        .build()) {
            InMemoryRunStore store = new InMemoryRunStore();
            Agent<String> agent = Agent.builder("writer")
                    .model(ScriptedModel.byTurn(text("Hello")))
                    .observer(telemetry.observer())
                    .store(store)
                    .build();
            try (LangbraidServer server = LangbraidServer.builder()
                    .agent(agent)
                    .runContext((request, segment) -> TraceContext.extract(
                            telemetry.openTelemetry(), request.headers()).wrap(segment))
                    .bind("127.0.0.1", 0)
                    .start()) {
                HttpResponse<String> started = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(server.uri() + "/v1/runs"))
                                .header("traceparent", "00-" + traceId + "-" + clientSpan + "-01")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"target\":\"writer\",\"input\":\"Hi\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(201, started.statusCode(), started.body());
                // Closing the SDK empties the exporter.
                run = awaitSpan(telemetry, spans, "invoke_agent writer");
            }
        }

        assertEquals(traceId, run.getTraceId());
        assertEquals(clientSpan, run.getParentSpanId());
        assertTrue(run.getParentSpanContext().isRemote());
    }

    @Test
    void injectsNothingWithoutACurrentSpan() throws Exception {
        try (OtlpReceiver receiver = new OtlpReceiver();
                OtlpTelemetry telemetry = OtlpTelemetry.builder()
                        .endpoint(receiver.endpoint())
                        .protocol(OtlpTelemetry.Protocol.HTTP)
                        .build()) {
            assertTrue(TraceContext.inject(telemetry.openTelemetry()).isEmpty());
            var span = telemetry.openTelemetry().getTracer("test").spanBuilder("call").startSpan();
            try (var ignored = span.makeCurrent()) {
                assertTrue(ignored != null);
                String traceparent = TraceContext.inject(telemetry.openTelemetry())
                        .get("traceparent");
                assertTrue(traceparent.contains(span.getSpanContext().getTraceId()), traceparent);
            } finally {
                span.end();
            }
            assertFalse(TraceContext.inject(telemetry.openTelemetry()).containsKey("traceparent"));
        }
    }

    private static void run(OtlpTelemetry telemetry) {
        Agent<String> agent = Agent.builder("writer")
                .model(ScriptedModel.byTurn(text("Hello")))
                .observer(telemetry.observer())
                .store(new InMemoryRunStore())
                .build();
        assertEquals("Hello", agent.call("Hi"));
    }

    private static SpanData awaitSpan(OtlpTelemetry telemetry, InMemorySpanExporter spans,
            String name) throws InterruptedException {
        long until = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < until) {
            telemetry.flush(Duration.ofSeconds(1));
            var found = spans.getFinishedSpanItems().stream()
                    .filter(span -> span.getName().equals(name)).findFirst();
            if (found.isPresent()) {
                return found.get();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No span " + name + " in " + spans.getFinishedSpanItems());
    }
}
