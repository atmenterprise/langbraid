// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Carries a trace from one process to another, with the propagators that the application
 * configured: W3C {@code traceparent} and {@code tracestate} unless it chose others.
 *
 * <pre>{@code
 * // A server: run each segment in the trace of the request that started it.
 * LangbraidServer.builder()
 *         .runContext((request, segment) ->
 *                 TraceContext.extract(openTelemetry, request.headers()).wrap(segment))
 *
 * // An MCP client: send the current trace to the tool.
 * McpServers.builder()
 *         .callMeta(() -> TraceContext.inject(openTelemetry))
 * }</pre>
 */
public final class TraceContext {

    private TraceContext() {}

    /**
     * Reads the trace that the caller sent, such as an HTTP request's {@code traceparent}
     * header. Returns the current context if there is none.
     *
     * @param headers names in any case, each with its values
     */
    public static Context extract(OpenTelemetry openTelemetry, Map<String, List<String>> headers) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        Map<String, List<String>> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byName.putAll(headers);
        return openTelemetry.getPropagators().getTextMapPropagator()
                .extract(Context.current(), byName, new TextMapGetter<>() {
                    @Override
                    @SuppressWarnings("deprecation") // still abstract in the API we build on
                    public Iterable<String> keys(Map<String, List<String>> carrier) {
                        return carrier.keySet();
                    }

                    @Override
                    public String get(Map<String, List<String>> carrier, String key) {
                        List<String> values = carrier == null ? null : carrier.get(key);
                        return values == null || values.isEmpty() ? null : values.getFirst();
                    }
                });
    }

    /**
     * The current trace, as fields to send with a call to another process. Empty if no span is
     * current.
     */
    public static Map<String, String> inject(OpenTelemetry openTelemetry) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        Map<String, String> fields = new LinkedHashMap<>();
        openTelemetry.getPropagators().getTextMapPropagator()
                .inject(Context.current(), fields, (carrier, key, value) -> carrier.put(key, value));
        return Collections.unmodifiableMap(fields);
    }
}
