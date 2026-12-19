// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel.setup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * Sends a run through a Collector setup in {@code telemetry/} and reads it back from the
 * backends. Skipped unless {@code LANGBRAID_COLLECTOR_SETUP} names the setup that is running:
 *
 * <pre>
 * docker compose -f telemetry/jaeger/compose.yaml up -d
 * LANGBRAID_COLLECTOR_SETUP=jaeger mvn -pl langbraid-otel-setup -am verify \
 *     -Dtest=CollectorSetupTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 */
class CollectorSetupTest {

    private static final String SECRET_CARD = "4111 1111 1111 1111";

    record Item(String id) {}

    @Test
    void jaeger() throws Exception {
        assumeSetup("jaeger");
        // Over gRPC, to test both protocols across the setups.
        String traceId = sendARun(OtlpTelemetry.Protocol.GRPC, Backends.collectorGrpc());

        List<Backends.Span> spans = Backends.jaeger(traceId, found -> found.size() >= 4);

        assertSpans(spans.stream().map(Backends.Span::name).toList());
        String everything = new ObjectMapper().writeValueAsString(
                spans.stream().map(Backends.Span::attributes).toList());
        assertTrue(everything.contains("gen_ai.tool.call.arguments")
                && everything.contains(SECRET_CARD), "without redaction, content arrives");
    }

    @Test
    void tempoAndPrometheus() throws Exception {
        assumeSetup("tempo-prometheus");
        String traceId = sendARun(OtlpTelemetry.Protocol.HTTP, Backends.collectorHttp());

        assertSpans(Backends.tempo(traceId, found -> found.size() >= 4));
        var series = Backends.prometheus(
                "{__name__=~\"langbraid_run_duration.*_count\"}");
        assertFalse(series.isEmpty());
        assertTrue(Backends.prometheus("{__name__=~\"gen_ai_client_token_usage.*_count\"}")
                .size() > 0);
    }

    @Test
    void redactsAndSendsToTwoDestinations() throws Exception {
        assumeSetup("redact-two-destinations");
        String traceId = sendARun(OtlpTelemetry.Protocol.HTTP, Backends.collectorHttp());

        List<Backends.Span> spans = Backends.jaeger(traceId, found -> found.size() >= 4);
        assertSpans(Backends.tempo(traceId, found -> found.size() >= 4));

        assertSpans(spans.stream().map(Backends.Span::name).toList());
        String everything = new ObjectMapper().writeValueAsString(
                spans.stream().map(Backends.Span::attributes).toList());
        for (String removed : List.of("gen_ai.system_instructions", "gen_ai.tool.call.arguments",
                "gen_ai.tool.call.result")) {
            assertFalse(everything.contains(removed), removed + " was not removed");
        }
        assertFalse(everything.contains(SECRET_CARD), "the card number was not masked");
        assertTrue(everything.contains("gen_ai.tool.name"), "other attributes are kept");
    }

    /** Runs an agent that calls a tool, inside an application span, and returns the trace. */
    private static String sendARun(OtlpTelemetry.Protocol protocol, String endpoint) {
        try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
                .serviceName("langbraid-collector-test")
                .endpoint(endpoint)
                .protocol(protocol)
                .metricInterval(Duration.ofSeconds(1))
                .build()) {
            Agent<String> agent = Agent.builder("filer")
                    .instructions("File what you are given")
                    .model(ScriptedModel.byTurn(
                            toolCalls(toolCall("1", "save", "{\"id\":\"42\"}")),
                            text("Filed")))
                    .tools(Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                            (item, context) -> "saved " + item.id()))
                    .observer(telemetry.observer().withContent())
                    .store(new InMemoryRunStore())
                    .build();
            Span request = telemetry.openTelemetry().getTracer("test").spanBuilder("request")
                    .setAttribute("customer.note", "Pay with " + SECRET_CARD)
                    .startSpan();
            RunResult<String> result;
            try (var scope = request.makeCurrent()) {
                assertTrue(scope != null);
                result = agent.run("File item 42");
            } finally {
                request.end();
            }
            assertTrue(result instanceof RunResult.Completed<String>, result.toString());
            telemetry.flush(Duration.ofSeconds(10));
            return request.getSpanContext().getTraceId();
        }
    }

    private static void assertSpans(List<String> names) {
        assertTrue(names.contains("request"), names.toString());
        assertTrue(names.contains("invoke_agent filer"), names.toString());
        assertTrue(names.contains("execute_tool save"), names.toString());
        assertEquals(1, names.stream().filter(name -> name.startsWith("chat ")).distinct().count(),
                names.toString());
    }

    private static void assumeSetup(String name) {
        assumeTrue(name.equals(Backends.setup()), "set LANGBRAID_COLLECTOR_SETUP=" + name);
    }
}
