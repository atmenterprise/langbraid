// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel.setup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.mcp.McpServers;
import uk.appsthatmatter.langbraid.otel.TraceContext;
import uk.appsthatmatter.langbraid.server.LangbraidServer;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * One trace across three processes and two languages: a Python program starts a run on the
 * server, the Java agent calls an MCP tool written in Python, and the tool records its own
 * span. Jaeger must show all three services in one trace, each span under its caller.
 *
 * <p>Needs the Jaeger setup and {@code uv}. Skipped unless
 * {@code LANGBRAID_COLLECTOR_SETUP=jaeger}.
 */
class CrossLanguageTraceTest {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();

    @Test
    void aPythonClientTheJavaRuntimeAndAPythonToolShareOneTrace() throws Exception {
        assumeTrue("jaeger".equals(Backends.setup()), "set LANGBRAID_COLLECTOR_SETUP=jaeger");
        Map<String, String> otlp = Map.of(
                "OTEL_EXPORTER_OTLP_ENDPOINT", Backends.collectorHttp(),
                "OTEL_EXPORTER_OTLP_PROTOCOL", "http/protobuf");
        String traceId;
        try (OtlpTelemetry telemetry = OtlpTelemetry.builder()
                .serviceName("langbraid-java")
                .endpoint(Backends.collectorHttp())
                .protocol(OtlpTelemetry.Protocol.HTTP)
                .build();
                McpServers mcp = McpServers.builder()
                        .stdio("words", List.of("uv", "run", "--quiet", "--script",
                                ROOT.resolve("examples/telemetry/word_tool.py").toString()),
                                with(otlp, "OTEL_SERVICE_NAME", "word-tool"))
                        .allow("words", "word_count")
                        .rate("words", "word_count", ToolEffect.READ_ONLY)
                        .callMeta(() -> TraceContext.inject(telemetry.openTelemetry()))
                        .timeout(Duration.ofMinutes(3))
                        .build()) {
            Agent<String> counter = Agent.builder("counter")
                    .model(ScriptedModel.byTurn(
                            toolCalls(toolCall("1", "word_count", "{\"text\":\"tea for two\"}")),
                            text("Three words")))
                    .tools(mcp.tools("words"))
                    .observer(telemetry.observer())
                    .store(new InMemoryRunStore())
                    .build();
            try (LangbraidServer server = LangbraidServer.builder()
                    .agent(counter)
                    .runContext((request, segment) -> TraceContext.extract(
                            telemetry.openTelemetry(), request.headers()).wrap(segment))
                    .bind("127.0.0.1", 0)
                    .start()) {
                traceId = runPython(with(with(otlp, "LANGBRAID_URL", server.uri().toString()),
                        "PYTHONPATH", ROOT.resolve("clients/python").toString()));
            }
            telemetry.flush(Duration.ofSeconds(10));
        }

        List<Backends.Span> spans = Backends.jaeger(traceId, found -> found.stream()
                .map(Backends.Span::service).collect(Collectors.toSet()).size() == 3);

        assertEquals(Set.of("order-client", "langbraid-java", "word-tool"),
                spans.stream().map(Backends.Span::service).collect(Collectors.toSet()));
        Backends.Span client = only(spans, "place order");
        Backends.Span run = only(spans, "invoke_agent counter");
        Backends.Span call = only(spans, "execute_tool word_count");
        Backends.Span tool = only(spans, "tools/call word_count");
        assertEquals(client.spanId(), run.parentSpanId(), "the run is under the client's span");
        assertEquals(run.spanId(), call.parentSpanId());
        assertEquals(call.spanId(), tool.parentSpanId(), "the tool's span is under the call");
    }

    private static String runPython(Map<String, String> environment) throws Exception {
        ProcessBuilder python = new ProcessBuilder("uv", "run", "--quiet", "--script",
                ROOT.resolve("examples/telemetry/order_client.py").toString())
                .redirectErrorStream(true);
        python.environment().putAll(with(environment, "OTEL_SERVICE_NAME", "order-client"));
        Path output = Files.createTempFile("order-client", ".txt");
        Process process = python.redirectOutput(output.toFile()).start();
        boolean ended = process.waitFor(5, TimeUnit.MINUTES);
        if (!ended) {
            process.destroyForcibly();
        }
        String printed = Files.readString(output, StandardCharsets.UTF_8).trim();
        Files.delete(output);
        assertTrue(ended && process.exitValue() == 0, printed);
        return printed.lines().reduce((first, last) -> last).orElseThrow();
    }

    private static Backends.Span only(List<Backends.Span> spans, String name) {
        List<Backends.Span> found = spans.stream().filter(s -> s.name().equals(name)).toList();
        assertEquals(1, found.size(), name + " in " + spans);
        return found.getFirst();
    }

    private static Map<String, String> with(Map<String, String> map, String key, String value) {
        var copy = new java.util.HashMap<>(map);
        copy.put(key, value);
        return Map.copyOf(copy);
    }
}
