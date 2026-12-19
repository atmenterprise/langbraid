// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel.setup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Reads traces and metrics back from the backends of {@code telemetry/}, on their usual ports. */
final class Backends {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();
    private static final long WAIT_MILLIS = 60_000;

    private Backends() {}

    /** The setup to test, from {@code LANGBRAID_COLLECTOR_SETUP}, or null. */
    static String setup() {
        return System.getenv("LANGBRAID_COLLECTOR_SETUP");
    }

    /** Where the Collector takes OTLP over HTTP. */
    static String collectorHttp() {
        String endpoint = System.getenv("LANGBRAID_COLLECTOR_HTTP");
        return endpoint == null ? "http://localhost:4318" : endpoint;
    }

    /** Where the Collector takes OTLP over gRPC. */
    static String collectorGrpc() {
        String endpoint = System.getenv("LANGBRAID_COLLECTOR_GRPC");
        return endpoint == null ? "http://localhost:4317" : endpoint;
    }

    /** A span as a backend gives it back. */
    record Span(String service, String name, String spanId, String parentSpanId,
            JsonNode attributes) {}

    /** The trace's spans in Jaeger, once {@code ready} accepts them. */
    static List<Span> jaeger(String traceId, Predicate<List<Span>> ready) {
        return await("Jaeger trace " + traceId, () -> {
            JsonNode json = get("http://localhost:16686/api/traces/" + traceId);
            List<Span> spans = new ArrayList<>();
            if (json == null) {
                return spans;
            }
            for (JsonNode trace : json.path("data")) {
                for (JsonNode span : trace.path("spans")) {
                    String parent = null;
                    for (JsonNode reference : span.path("references")) {
                        if (reference.path("refType").asText().equals("CHILD_OF")) {
                            parent = reference.path("spanID").asText();
                        }
                    }
                    var tags = JSON.createObjectNode();
                    span.path("tags").forEach(tag -> tags.set(tag.path("key").asText(),
                            tag.path("value")));
                    spans.add(new Span(trace.at("/processes/" + span.path("processID").asText()
                            + "/serviceName").asText(), span.path("operationName").asText(),
                            span.path("spanID").asText(), parent, tags));
                }
            }
            return spans;
        }, ready);
    }

    /** The names of the trace's spans in Tempo, once {@code ready} accepts them. */
    static List<String> tempo(String traceId, Predicate<List<String>> ready) {
        return await("Tempo trace " + traceId, () -> {
            List<String> names = new ArrayList<>();
            for (String path : List.of("/api/v2/traces/", "/api/traces/")) {
                JsonNode json = get("http://localhost:3200" + path + traceId);
                if (json != null) {
                    json.findValues("name").forEach(name -> names.add(name.asText()));
                    break;
                }
            }
            return names;
        }, ready);
    }

    /** The series of a Prometheus query, once there are some. */
    static JsonNode prometheus(String query) {
        return await("Prometheus " + query, () -> {
            JsonNode json = get("http://localhost:9090/api/v1/query?query="
                    + URLEncoder.encode(query, StandardCharsets.UTF_8));
            return json == null ? JSON.createArrayNode() : json.at("/data/result");
        }, result -> !result.isEmpty());
    }

    private interface Read<T> {
        T read() throws IOException, InterruptedException;
    }

    private static <T> T await(String what, Read<T> read, Predicate<T> ready) {
        long until = System.currentTimeMillis() + WAIT_MILLIS;
        T last = null;
        try {
            while (System.currentTimeMillis() < until) {
                last = read.read();
                if (ready.test(last)) {
                    return last;
                }
                Thread.sleep(1000);
            }
        } catch (IOException e) {
            throw new AssertionError("Couldn't read " + what, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new AssertionError(what + " never had what was expected. Last: " + last);
    }

    /** The JSON at the URL, or null if it isn't there yet. */
    private static JsonNode get(String url) throws IOException, InterruptedException {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json").timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
    }
}
