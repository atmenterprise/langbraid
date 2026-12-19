// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.telemetry;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;
import uk.appsthatmatter.langbraid.otel.OpenTelemetryObserver;

/**
 * Sends a run's traces and metrics to an OpenTelemetry Collector over OTLP. The SDK is set up
 * from the standard OTEL_* environment variables, so any exporter or collector works; by default
 * it sends to http://localhost:4318.
 *
 * <p>The agent runs two tools at once and calls another agent, so the trace shows parallel and
 * nested spans. Stopping the collector does not stop or slow the run.
 */
public final class TelemetryExample {

    record City(String city) {}

    private TelemetryExample() {}

    public static void main(String[] args) {
        OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
                .addPropertiesSupplier(() -> Map.of(
                        "otel.service.name", "langbraid-example",
                        "otel.exporter.otlp.protocol", "http/protobuf",
                        "otel.logs.exporter", "none"))
                .build()
                .getOpenTelemetrySdk();
        ChatModel model = Models.fromArgs(args);
        OpenTelemetryObserver observer = OpenTelemetryObserver.create(sdk);

        Agent<String> advisor = Agent.builder("advisor")
                .model(model)
                .instructions("Give one short piece of advice about the weather you are told.")
                .observer(observer)
                .build();
        Tool weather = Tools.of("weather", "Today's weather in a city.", City.class,
                ToolEffect.READ_ONLY, (in, ctx) -> switch (in.city().toLowerCase(Locale.ROOT)) {
                    case "leeds" -> "Rain, 9 degrees Celsius";
                    case "york" -> "Sunny, 14 degrees Celsius";
                    default -> "No forecast for " + in.city();
                });
        Agent<String> forecaster = Agent.builder("forecaster")
                .model(model)
                .instructions("First call weather for both cities at once. Then you must call"
                        + " advisor once, with the weather of the wetter city. Only then answer,"
                        + " in two sentences.")
                .tools(weather, advisor.asTool("Advises what to wear for some weather"))
                .observer(observer)
                .build();

        long started = System.nanoTime();
        RunResult<String> result = forecaster.run("What is the weather in Leeds and York?");
        long millis = (System.nanoTime() - started) / 1_000_000;

        RunRecord record = forecaster.runRecord(result.run());
        System.out.println(RunTimeline.render(record));
        System.out.println(RunGraph.of(record).toMermaid());
        System.out.printf("Run took %d ms. Flushing telemetry...%n", millis);
        sdk.shutdown().join(10, TimeUnit.SECONDS);
    }
}
