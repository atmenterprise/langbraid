// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** Answers requests in order, repeating the last answer, and keeps what it received. */
final class LocalServer implements AutoCloseable {

    record Answer(int status, String contentType, Map<String, String> headers, String body) {}

    record Received(String path, Headers headers, JsonNode body) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final List<Answer> answers;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    private LocalServer(List<Answer> answers) throws IOException {
        this.answers = answers;
        server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    static LocalServer json(int status, Map<String, String> headers, String body)
            throws IOException {
        return new LocalServer(List.of(new Answer(status, "application/json", headers, body)));
    }

    /** One streamed response for each request. */
    static LocalServer streams(String... bodies) throws IOException {
        return new LocalServer(List.of(bodies).stream()
                .map(body -> new Answer(200, "text/event-stream", Map.of(), body)).toList());
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    List<Received> received() {
        return received;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Answer answer = answers.get(Math.min(received.size(), answers.size() - 1));
            received.add(new Received(exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders(), JSON.readTree(exchange.getRequestBody())));
            exchange.getResponseHeaders().set("Content-Type", answer.contentType());
            answer.headers().forEach(exchange.getResponseHeaders()::set);
            byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
