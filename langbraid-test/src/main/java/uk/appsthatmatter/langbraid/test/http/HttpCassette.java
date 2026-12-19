// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * A local HTTP server that replays a cassette file, or records one from a real service.
 *
 * <p>Point the client under test at {@link #uri()}. In {@link Mode#REPLAY} each request must
 * match the next recorded one exactly, which checks what the client sends as well as how it
 * reads the response. Request headers are never saved, so credentials stay out of cassettes.
 */
public final class HttpCassette implements AutoCloseable {

    /** What a cassette does with traffic. */
    public enum Mode {
        /** Answers from the cassette and reports any request that differs. The default. */
        REPLAY,
        /** Sends every request to the real service and saves the traffic as a new cassette. */
        RECORD,
        /** Like REPLAY, but saves requests for hand-written responses that have none yet. */
        FILL;

        /** Reads the system property {@code langbraid.cassettes}, for example {@code -Dlangbraid.cassettes=record}. */
        public static Mode fromSystemProperty() {
            return valueOf(System.getProperty("langbraid.cassettes", "replay")
                    .toUpperCase(Locale.ROOT));
        }
    }

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
    private static final Set<String> HEADERS_NOT_FORWARDED = Set.of(
            "host", "content-length", "connection", "expect", "upgrade", "accept-encoding");

    private final HttpServer server;
    private final Path file;
    private final Mode mode;
    private final URI upstream;
    private final Cassette cassette;
    private final int hangAfterBytes;
    private final List<String> problems = new CopyOnWriteArrayList<>();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private int next;
    private boolean changed;

    private HttpCassette(
            Path file, Mode mode, URI upstream, Cassette cassette, int hangAfterBytes) {
        this.file = file;
        this.mode = mode;
        this.upstream = upstream;
        this.cassette = cassette;
        this.hangAfterBytes = hangAfterBytes;
        try {
            server = HttpServer.create(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    /**
     * Opens a cassette file.
     *
     * @param upstream the real service, used only when recording
     */
    public static HttpCassette open(Path file, Mode mode, URI upstream) {
        Cassette cassette = mode == Mode.RECORD
                ? new Cassette(Cassette.RECORDED, List.of())
                : read(file);
        return new HttpCassette(file, mode, upstream, cassette, -1);
    }

    /** Replays the first response of a cassette, but stops after some bytes and never ends. */
    public static HttpCassette replayThenHang(Path file, int bytes) {
        return new HttpCassette(file, Mode.REPLAY, null, read(file), bytes);
    }

    /** Gives the same response to every request. */
    public static HttpCassette always(int status, String contentType, String body) {
        Cassette.Exchange exchange = new Cassette.Exchange(
                null, Cassette.Response.of(status, contentType, body));
        return new HttpCassette(null, Mode.FILL, null, new Cassette("fixed", repeat(exchange)), -1);
    }

    /** Accepts requests and never responds. */
    public static HttpCassette hanging() {
        return new HttpCassette(null, Mode.FILL, null, new Cassette("hanging", List.of()), 0);
    }

    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** The JSON bodies received so far. */
    public List<JsonNode> requests() {
        return List.copyOf(requests);
    }

    /** Requests that did not match the cassette, described for a test failure. */
    public List<String> problems() {
        return List.copyOf(problems);
    }

    /** Stops the server, and saves the cassette if this recorded or filled anything. */
    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        if (file != null && (mode == Mode.RECORD || changed)) {
            try {
                Files.createDirectories(file.getParent());
                JSON.writeValue(file.toFile(), cassette);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Cassette.Request request = new Cassette.Request(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().toString(),
                    parse(body));
            requests.add(request.body() == null ? NullNode.getInstance() : request.body());
            Cassette.Response response = mode == Mode.RECORD
                    ? forward(exchange, request, body)
                    : answer(request);
            if (response == null) {
                awaitClose();
                return;
            }
            send(exchange, response);
        }
    }

    private synchronized Cassette.Response answer(Cassette.Request request) {
        if (next >= cassette.exchanges().size()) {
            if (hangAfterBytes != 0) {
                problems.add("Unexpected request " + (next + 1) + ": " + request);
            }
            return hangAfterBytes == 0 ? null : Cassette.Response.of(599, "text/plain", "");
        }
        Cassette.Exchange expected = cassette.exchanges().get(next);
        if (expected.request() == null && mode == Mode.FILL) {
            cassette.exchanges().set(next, new Cassette.Exchange(request, expected.response()));
            changed = true;
        } else if (!request.equals(expected.request())) {
            problems.add("Request " + (next + 1) + " differs from the cassette.\nExpected: "
                    + expected.request() + "\nActual:   " + request);
        }
        next++;
        return expected.response();
    }

    private Cassette.Response forward(
            HttpExchange exchange, Cassette.Request request, byte[] body) throws IOException {
        HttpRequest.Builder forwarded = HttpRequest.newBuilder(upstream.resolve(request.path()))
                .method(request.method(), HttpRequest.BodyPublishers.ofByteArray(body));
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (!HEADERS_NOT_FORWARDED.contains(name.toLowerCase(Locale.ROOT))) {
                values.forEach(value -> forwarded.header(name, value));
            }
        });
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> reply =
                    client.send(forwarded.build(), HttpResponse.BodyHandlers.ofString());
            Cassette.Response response = Cassette.Response.of(reply.statusCode(),
                    reply.headers().firstValue("content-type").orElse("text/plain"),
                    reply.body());
            synchronized (this) {
                cassette.exchanges().add(new Cassette.Exchange(request, response));
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while recording");
        }
    }

    private void send(HttpExchange exchange, Cassette.Response response) throws IOException {
        byte[] body = response.bytes();
        exchange.getResponseHeaders().add("Content-Type", response.contentType());
        if (hangAfterBytes > 0) {
            exchange.sendResponseHeaders(response.status(), 0);
            OutputStream out = exchange.getResponseBody();
            out.write(body, 0, Math.min(hangAfterBytes, body.length));
            out.flush();
            awaitClose();
            return;
        }
        exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
        exchange.getResponseBody().write(body);
    }

    private void awaitClose() {
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static JsonNode parse(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        try {
            return JSON.readTree(text);
        } catch (IOException e) {
            return TextNode.valueOf(text);
        }
    }

    private static Cassette read(Path file) {
        try {
            return JSON.readValue(file.toFile(), Cassette.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read cassette " + file, e);
        }
    }

    private static List<Cassette.Exchange> repeat(Cassette.Exchange exchange) {
        return Collections.nCopies(100, exchange);
    }
}
