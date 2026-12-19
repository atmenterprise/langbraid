// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

@Timeout(20)
class OpenTelemetryObserverTest {

    record City(String city) {}

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(spans))
                    .build())
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
            .build();
    private final List<SpanContext> currentInTools = new CopyOnWriteArrayList<>();

    @AfterEach
    void close() {
        sdk.close();
    }

    private Tool weather() {
        return Tools.of("weather", "Weather in a city", City.class, ToolEffect.READ_ONLY,
                (city, context) -> {
                    currentInTools.add(Span.current().getSpanContext());
                    return "Sunny in " + city.city();
                });
    }

    private Agent<String> forecaster(RunObserver observer) {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.of(text("Pack a hat")))
                .build();
        return Agent.builder("forecaster")
                .model(ScriptedModel.of(
                        toolCalls(toolCall("1", "weather", "{\"city\":\"Leeds\"}"),
                                toolCall("2", "weather", "{\"city\":\"York\"}"),
                                toolCall("3", "helper", "{\"input\":\"Advice?\"}")),
                        text("Sunny, pack a hat")))
                .tools(weather(), helper.asTool("Gives advice"))
                .observer(observer)
                .build();
    }

    @Test
    void oneTraceShowsTheRunItsCallsAndANestedAgent() {
        Agent<String> agent = forecaster(OpenTelemetryObserver.create(sdk));
        RunResult<String> result = agent.run("Weather in Leeds and York?");

        List<SpanData> all = spans.getFinishedSpanItems();
        SpanData run = only(all, "invoke_agent forecaster");
        assertFalse(run.getParentSpanContext().isValid());
        assertEquals(1, all.stream().map(SpanData::getTraceId).distinct().count());
        List<SpanData> chats = named(all, "chat scripted");
        assertEquals(3, chats.size());
        List<SpanData> weather = named(all, "execute_tool weather");
        assertEquals(2, weather.size());
        SpanData helperTool = only(all, "execute_tool helper");
        for (SpanData child : List.of(weather.get(0), weather.get(1), helperTool)) {
            assertEquals(run.getSpanId(), child.getParentSpanId());
        }
        SpanData helperRun = only(all, "invoke_agent helper");
        assertEquals(helperTool.getSpanId(), helperRun.getParentSpanId());
        assertEquals(2, chats.stream()
                .filter(chat -> chat.getParentSpanId().equals(run.getSpanId())).count());
        assertEquals(1, chats.stream()
                .filter(chat -> chat.getParentSpanId().equals(helperRun.getSpanId())).count());

        // Each tool runs with its own span current, so its own instrumentation nests under it.
        assertEquals(weather.stream().map(SpanData::getSpanId).collect(Collectors.toSet()),
                currentInTools.stream().map(SpanContext::getSpanId).collect(Collectors.toSet()));

        assertEquals("completed", run.getAttributes().get(AttributeKey.stringKey("langbraid.status")));
        assertEquals(result.run().value(),
                run.getAttributes().get(AttributeKey.stringKey("langbraid.run.id")));
        SpanData chat = chats.getFirst();
        assertEquals("test", chat.getAttributes().get(AttributeKey.stringKey("gen_ai.provider.name")));
        assertEquals(10L, chat.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertTrue(agent.runRecord(result.run()).toJson().contains(run.getTraceId()),
                "the run record names the trace");
        assertNull(weather.getFirst().getAttributes()
                .get(AttributeKey.stringKey("gen_ai.tool.call.arguments")), "no content by default");
    }

    @Test
    void recordsContentOnlyWhenAsked() {
        forecaster(OpenTelemetryObserver.create(sdk).withContent()).run("Weather?");

        SpanData weather = named(spans.getFinishedSpanItems(), "execute_tool weather").getFirst();
        assertTrue(weather.getAttributes()
                .get(AttributeKey.stringKey("gen_ai.tool.call.result")).startsWith("Sunny in"));
    }

    @Test
    void aResumedRunStartsANewTraceLinkedToTheLastOne() {
        Agent<String> agent = Agent.builder("writer")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "weather", "{\"city\":\"Leeds\"}")),
                        text("Sunny")))
                .tools(weather())
                .requireApproval("weather")
                .observer(OpenTelemetryObserver.create(sdk))
                .build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Weather?"));
        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));

        List<SpanData> runs = named(spans.getFinishedSpanItems(), "invoke_agent writer");
        assertEquals(2, runs.size());
        SpanData first = runs.get(0);
        SpanData second = runs.get(1);
        assertEquals("awaiting_decision",
                first.getAttributes().get(AttributeKey.stringKey("langbraid.status")));
        assertNotEquals(first.getTraceId(), second.getTraceId());
        assertEquals(first.getSpanContext().getSpanId(),
                second.getLinks().getFirst().getSpanContext().getSpanId());
        String record = agent.runRecord(waiting.run()).toJson();
        assertTrue(record.indexOf(first.getTraceId()) < record.indexOf(second.getTraceId()));
    }

    @Test
    void metricsNeverNameARun() {
        RunResult<String> result =
                forecaster(OpenTelemetryObserver.create(sdk)).run("Weather?");

        Collection<MetricData> collected = metrics.collectAllMetrics();
        Set<String> names = collected.stream().map(MetricData::getName).collect(Collectors.toSet());
        assertTrue(names.containsAll(Set.of("gen_ai.client.operation.duration",
                "gen_ai.client.token.usage", "langbraid.run.duration", "langbraid.tool.duration")),
                names::toString);
        Set<String> keys = new HashSet<>();
        collected.forEach(metric -> metric.getData().getPoints()
                .forEach(point -> point.getAttributes().forEach((key, value) -> {
                    keys.add(key.getKey());
                    assertFalse(value.toString().contains(result.run().value()));
                })));
        assertEquals(Set.of("gen_ai.operation.name", "gen_ai.provider.name",
                "gen_ai.request.model", "gen_ai.token.type", "gen_ai.agent.name",
                "langbraid.status", "gen_ai.tool.name"), keys);
    }

    @Test
    void aStalledExporterDoesNotDelayTheRun() {
        SpanExporter stalled = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> batch) {
                try {
                    Thread.sleep(Duration.ofSeconds(30));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return CompletableResultCode.ofFailure();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
        SdkTracerProvider tracing = SdkTracerProvider.builder()
                .addSpanProcessor(BatchSpanProcessor.builder(stalled)
                        .setScheduleDelay(Duration.ofMillis(1))
                        .setMaxExportBatchSize(1)
                        .build())
                .build();
        OpenTelemetry stalledSdk = OpenTelemetrySdk.builder().setTracerProvider(tracing).build();

        long started = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            assertEquals("Sunny, pack a hat", forecaster(OpenTelemetryObserver.create(stalledSdk))
                    .call("Weather?"));
        }
        Duration took = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(took.toMillis() < 2000, "20 runs took " + took);
        tracing.shutdown();
    }

    private static List<SpanData> named(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
                .toList();
    }

    private static SpanData only(List<SpanData> spans, String name) {
        List<SpanData> matching = named(spans, name);
        assertEquals(1, matching.size(), name);
        return matching.getFirst();
    }
}
