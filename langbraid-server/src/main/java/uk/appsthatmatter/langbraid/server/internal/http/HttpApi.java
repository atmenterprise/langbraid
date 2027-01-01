// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.server.access.Request;
import uk.appsthatmatter.langbraid.server.internal.ApiException;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;
import uk.appsthatmatter.langbraid.server.internal.run.EventId;
import uk.appsthatmatter.langbraid.server.internal.run.LiveRun;
import uk.appsthatmatter.langbraid.server.internal.run.Runs;
import uk.appsthatmatter.langbraid.server.internal.run.ServerLog;

/** The routes of {@code spec/server.openapi.json}. */
public final class HttpApi {

    private static final Logger LOG = LoggerFactory.getLogger(HttpApi.class);
    private static final Pattern RUN = Pattern.compile(
            "^/v1/runs/([^/]+)(/events|/decisions|/resume|/cancel|/record|/timeline|/graph)?$");
    private static final Pattern CONVERSATION = Pattern.compile("^/v1/conversations/([^/]+)$");
    private static final int MAX_BODY = 1 << 20;
    private static final long KEEP_ALIVE_MILLIS = 15_000;
    private static final String OPENAPI = "/uk/appsthatmatter/langbraid/server/server.openapi.json";

    private final Runs runs;
    private final Authenticator authenticator;

    public HttpApi(Runs runs, Authenticator authenticator) {
        this.runs = runs;
        this.authenticator = authenticator;
    }

    public void handle(HttpExchange exchange) {
        // Not try-with-resources: an error is sent before the exchange closes.
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            route(exchange);
        } catch (ApiException e) {
            sendError(exchange, e);
        } catch (IOException e) {
            // The client went away. A run never depends on its connection.
        } catch (RuntimeException e) {
            LOG.warn("Request {} {} failed", exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(), e);
            sendError(exchange, new ApiException(500, "internal", "The server failed"));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (path.equals("/v1/openapi.json") && method.equals("GET")) {
            sendOpenApi(exchange);
            return;
        }
        Request request = new Request(method, path, exchange.getRequestHeaders(),
                exchange.getRemoteAddress());
        Caller caller = authenticator.identify(request);
        if (caller == null) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            throw new ApiException(401, "unauthenticated", "Authenticate first");
        }
        if (path.equals("/v1/targets")) {
            allow(method, "GET");
            send(exchange, 200, runs.targets(caller));
            return;
        }
        if (method.equals("POST")) {
            requireJson(exchange);
        }
        if (path.equals("/v1/runs")) {
            allow(method, "POST");
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if (key != null && (key.isBlank() || key.length() > 255)) {
                throw ApiException.badRequest("Idempotency-Key has 1 to 255 characters");
            }
            Runs.Started started = runs.start(request, caller, key, body(exchange));
            exchange.getResponseHeaders().set("Location",
                    "/v1/runs/" + started.run().path("id").asText());
            send(exchange, started.created() ? 201 : 200, started.run());
            return;
        }
        Matcher conversation = CONVERSATION.matcher(path);
        if (conversation.matches()) {
            if (method.equals("DELETE")) {
                runs.deleteConversation(caller, conversation.group(1));
                exchange.sendResponseHeaders(204, -1);
            } else {
                allow(method, "GET", "GET or DELETE");
                send(exchange, 200, runs.conversation(caller, conversation.group(1)));
            }
            return;
        }
        Matcher matcher = RUN.matcher(path);
        if (!matcher.matches()) {
            throw ApiException.notFound();
        }
        String id = matcher.group(1);
        String action = matcher.group(2) == null ? "" : matcher.group(2);
        switch (action) {
            case "" -> {
                allow(method, "GET");
                send(exchange, 200, runs.describe(runs.visible(caller, id)));
            }
            case "/events" -> {
                allow(method, "GET");
                stream(exchange, runs.visible(caller, id));
            }
            case "/decisions" -> {
                if (method.equals("GET")) {
                    ObjectNode json = ServerJson.object();
                    json.set("pending", runs.pendingJson(runs.visible(caller, id)));
                    send(exchange, 200, json);
                } else {
                    allow(method, "POST");
                    send(exchange, 202, runs.decide(request, caller, id, body(exchange)));
                }
            }
            case "/resume" -> {
                allow(method, "POST");
                send(exchange, 202, runs.resume(request, caller, id));
            }
            case "/cancel" -> {
                allow(method, "POST");
                send(exchange, 202, runs.cancel(request, caller, id));
            }
            case "/record" -> {
                allow(method, "GET");
                sendText(exchange, 200, "application/json",
                        runs.record(runs.visible(caller, id)).toJson());
            }
            case "/timeline" -> {
                allow(method, "GET");
                sendText(exchange, 200, "text/plain; charset=utf-8",
                        RunTimeline.render(runs.record(runs.visible(caller, id))));
            }
            case "/graph" -> {
                allow(method, "GET");
                RunRecord record = runs.record(runs.visible(caller, id));
                RunGraph graph = RunGraph.of(record);
                if ("mermaid".equals(query(exchange, "format"))) {
                    sendText(exchange, 200, "text/plain; charset=utf-8", graph.toMermaid());
                } else {
                    sendText(exchange, 200, "application/json", graph.toJson());
                }
            }
            default -> throw ApiException.notFound();
        }
    }

    /**
     * Sends the run's events after {@code Last-Event-ID}, or the {@code after} query parameter,
     * as server-sent events. Ends with an {@code end} event holding the run's status once the
     * run stops running: when it finishes, pauses or the server stops.
     */
    private void stream(HttpExchange exchange, ServerLog.Accepted run) throws IOException {
        String last = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        EventId after = EventId.parse(last != null ? last : query(exchange, "after"));
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        String id = run.info().id().value();
        try {
            while (true) {
                LiveRun live = runs.live(id);
                List<LiveRun.Event> events = live != null
                        ? live.after(after, KEEP_ALIVE_MILLIS)
                        : kept(id, after);
                for (LiveRun.Event event : events) {
                    write(out, "id: " + event.id() + "\nevent: " + event.type()
                            + "\ndata: " + event.json() + "\n\n");
                    after = event.id();
                }
                if (events.isEmpty()) {
                    if (live != null && live.isRunning()) {
                        write(out, ": keep-alive\n\n");
                    } else if (runs.live(id) == null || !runs.live(id).isRunning()) {
                        write(out, "event: end\ndata: "
                                + ServerJson.write(runs.describe(run)) + "\n\n");
                        return;
                    }
                }
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<LiveRun.Event> kept(String id, EventId after) {
        return runs.log().events(id).stream()
                .map(event -> new LiveRun.Event(EventId.parse(event.path("id").asText()),
                        event.path("type").asText(), ServerJson.write(event)))
                .filter(event -> event.id().compareTo(after) > 0)
                .toList();
    }

    /**
     * Refuses a POST whose body isn't declared as JSON. A browser can send a form or plain text
     * to any site without asking it first, but not JSON, so this stops other web pages from
     * acting for a user whose browser can reach the server.
     */
    private static void requireJson(HttpExchange exchange) {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.toLowerCase(java.util.Locale.ROOT).trim()
                .startsWith("application/json")) {
            throw new ApiException(415, "unsupported_media_type",
                    "Send Content-Type: application/json");
        }
    }

    private static void allow(String method, String allowed) {
        allow(method, allowed, allowed);
    }

    private static void allow(String method, String allowed, String use) {
        if (!method.equals(allowed)) {
            throw new ApiException(405, "method_not_allowed", "Use " + use);
        }
    }

    private static JsonNode body(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                throw new ApiException(413, "too_large", "The body is over 1 MiB");
            }
            if (bytes.length == 0) {
                return ServerJson.object();
            }
            JsonNode json = ServerJson.read(new String(bytes, StandardCharsets.UTF_8));
            if (!json.isObject()) {
                throw ApiException.badRequest("The body is a JSON object");
            }
            return json;
        }
    }

    private static String query(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            if (URLDecoder.decode(key, StandardCharsets.UTF_8).equals(name)) {
                return equals < 0 ? "" : URLDecoder.decode(
                        pair.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void sendOpenApi(HttpExchange exchange) throws IOException {
        try (InputStream in = HttpApi.class.getResourceAsStream(OPENAPI)) {
            if (in == null) {
                throw ApiException.notFound();
            }
            sendText(exchange, 200, "application/json",
                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void send(HttpExchange exchange, int status, JsonNode body)
            throws IOException {
        sendText(exchange, status, "application/json", ServerJson.write(body));
    }

    private static void sendText(HttpExchange exchange, int status, String type, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sendError(HttpExchange exchange, ApiException error) {
        try {
            ObjectNode body = ServerJson.object()
                    .put("error", error.code())
                    .put("message", error.getMessage());
            body.setAll(error.details());
            send(exchange, error.status(), body);
        } catch (IOException | RuntimeException e) {
            // The response had begun, or the client went away.
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
    }
}
