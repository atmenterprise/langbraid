// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.spikes.protocol.OrderGraph.Order;

/**
 * A small HTTP API of our own, the alternative to A2A:
 *
 * <pre>
 * POST /v1/runs                     start; Idempotency-Key header
 * GET  /v1/runs/{id}                status and pending decisions
 * GET  /v1/runs/{id}/events         server-sent events; Last-Event-ID to reconnect
 * POST /v1/runs/{id}/decisions      approve, reject or replace arguments; resumes the run
 * GET  /v1/runs/{id}/record         the run record
 * </pre>
 *
 * <p>Every request needs {@code Authorization: Bearer <user>}. In the prototype the token is the
 * user's name; a real server asks the application's authentication hook.
 */
final class OwnHttpServer implements AutoCloseable {

    private static final Pattern RUN = Pattern.compile("^/v1/runs/([^/]+)(/events|/decisions|/record)?$");

    private final Runs runs;
    private final HttpServer server;

    OwnHttpServer(Runs runs) throws IOException {
        this.runs = runs;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/runs", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            route(exchange);
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        try {
            String user = authenticate(exchange);
            if (user == null) {
                send(exchange, 401, Map.of("error", "unauthenticated"));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (path.equals("/v1/runs") && method.equals("POST")) {
                start(exchange, user);
                return;
            }
            Matcher m = RUN.matcher(path);
            if (!m.matches()) {
                send(exchange, 404, Map.of("error", "not_found"));
                return;
            }
            String id = m.group(1);
            String action = m.group(2) == null ? "" : m.group(2);
            switch (method + " " + action) {
                case "GET " -> send(exchange, 200, describe(runs.get(user, id)));
                case "GET /events" -> stream(exchange, runs.get(user, id));
                case "POST /decisions" -> decide(exchange, user, id);
                case "GET /record" -> sendJson(exchange, 200, runs.record(user, id));
                default -> send(exchange, 405, Map.of("error", "method_not_allowed"));
            }
        } catch (Runs.NotFound e) {
            send(exchange, 404, Map.of("error", "not_found"));
        } catch (Runs.Conflict e) {
            send(exchange, 409, Map.of("error", "conflict", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            send(exchange, 400, Map.of("error", "bad_request", "message", String.valueOf(e.getMessage())));
        } catch (IOException e) {
            // The client went away. The run carries on.
        }
    }

    private static String authenticate(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
    }

    private void start(HttpExchange exchange, String user) throws IOException {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null) {
            throw new IllegalArgumentException("Idempotency-Key is required");
        }
        JsonNode body = Runs.read(new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8));
        Order input = Runs.JSON.convertValue(body.path("input"), Order.class);
        int before = runs.started();
        Runs.Run run = runs.start(user, key, input);
        send(exchange, runs.started() > before ? 201 : 200, describe(run));
    }

    private void decide(HttpExchange exchange, String user, String id) throws IOException {
        JsonNode body = Runs.read(new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8));
        // A "decidedBy" field in the body is ignored on purpose.
        List<Runs.DecisionRequest> requests = new ArrayList<>();
        for (JsonNode d : body.path("decisions")) {
            requests.add(new Runs.DecisionRequest(d.path("callId").asText(),
                    d.path("outcome").asText(),
                    d.hasNonNull("reason") ? d.path("reason").asText() : null,
                    d.has("arguments") ? d.path("arguments").toString() : null));
        }
        send(exchange, 202, describe(runs.decide(user, id, requests)));
    }

    /**
     * Streams events after Last-Event-ID until the run stops running. A reconnecting client gets
     * recorded events again, with completed text in one piece.
     */
    private static void stream(HttpExchange exchange, Runs.Run run) throws IOException {
        String last = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        long after = last == null ? 0 : Long.parseLong(last);
        boolean live = last == null;
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        try {
            while (true) {
                List<Runs.Event> events = run.after(after, live);
                if (events.isEmpty()) {
                    out.write(("event: end\ndata: " + Runs.write(describe(run)) + "\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                for (Runs.Event event : events) {
                    out.write(("id: " + event.id() + "\nevent: " + event.type() + "\ndata: "
                            + event.json() + "\n\n").getBytes(StandardCharsets.UTF_8));
                    after = event.id();
                }
                out.flush();
                live = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, Object> describe(Runs.Run run) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", run.id());
        json.put("status", run.status());
        if (!run.pending().isEmpty()) {
            json.put("pending", Runs.read(Runs.pendingJson(run.pending())));
        }
        if (run.outputJson() != null) {
            json.put("output", Runs.read(run.outputJson()));
        }
        return json;
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        sendJson(exchange, status, Runs.write(body));
    }

    private static void sendJson(HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
