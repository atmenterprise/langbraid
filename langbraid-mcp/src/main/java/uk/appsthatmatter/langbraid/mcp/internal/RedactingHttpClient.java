// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import reactor.adapter.JdkFlowAdapter;
import reactor.core.publisher.Flux;

/**
 * Takes a server's secrets out of its responses before the MCP SDK sees them. The SDK logs some
 * responses as they came, also as warnings, and quotes them in errors.
 *
 * <p>A credential that is only a short word or number stays in the raw text, where it can't be
 * told from the protocol. {@link Authorization#reader()} finds it in strings.
 */
final class RedactingHttpClient extends HttpClient {

    /** As much as the SDK reads of one message. */
    private static final int LONGEST_LINE = 17 * 1024 * 1024;

    private final HttpClient client;
    private final Authorization authorization;

    private RedactingHttpClient(HttpClient client, Authorization authorization) {
        this.client = client;
        this.authorization = authorization;
    }

    static HttpClient.Builder builder(Authorization authorization) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(Version.HTTP_1_1)
                // A redirect could take the authorization header to another host.
                .followRedirects(Redirect.NEVER);
        return authorization.hidesSomething() ? new Builder(builder, authorization) : builder;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        return cleaned(client.sendAsync(request, handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
            HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> promises) {
        return cleaned(client.sendAsync(request, handler, promises));
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return new Response<>(client.send(request, handler), authorization);
    }

    /** Cancelling the result stops the request, as it does without this class. */
    private <T> CompletableFuture<HttpResponse<T>> cleaned(
            CompletableFuture<HttpResponse<T>> sent) {
        CompletableFuture<HttpResponse<T>> result = new CompletableFuture<>();
        sent.whenComplete((response, failure) -> {
            if (failure != null) {
                result.completeExceptionally(failure);
            } else if (!result.complete(new Response<>(response, authorization))) {
                discard(response.body());
            }
        });
        result.whenComplete((response, failure) -> {
            if (result.isCancelled()) {
                sent.cancel(true);
            }
        });
        return result;
    }

    /** Releases the connection of a response that nobody will read. */
    private static void discard(Object body) {
        if (body instanceof Flow.Publisher<?> publisher) {
            JdkFlowAdapter.flowPublisherToFlux(publisher).subscribe().dispose();
        }
    }

    private static final class Response<T> implements HttpResponse<T> {

        private final HttpResponse<T> response;
        private final HttpHeaders headers;
        private final T body;

        Response(HttpResponse<T> response, Authorization authorization) {
            this.response = response;
            this.headers = clean(response.headers(), authorization);
            this.body = clean(response.body(), authorization);
        }

        private static HttpHeaders clean(HttpHeaders headers, Authorization authorization) {
            Map<String, List<String>> result = new LinkedHashMap<>();
            headers.map().forEach((name, values) -> result.put(name,
                    // The session's ID has to be sent back as it is.
                    name.equalsIgnoreCase("Mcp-Session-Id")
                            ? values
                            : values.stream().map(authorization::redact).toList()));
            return HttpHeaders.of(result, (name, value) -> true);
        }

        /** The SDK reads every body as a publisher of buffers, the only type given back. */
        @SuppressWarnings("unchecked")
        private static <T> T clean(T body, Authorization authorization) {
            if (!(body instanceof Flow.Publisher<?> publisher)) {
                throw new IllegalStateException("Only bodies that are published can be read");
            }
            Flow.Publisher<List<ByteBuffer>> raw = (Flow.Publisher<List<ByteBuffer>>) publisher;
            return (T) JdkFlowAdapter.publisherToFlowPublisher(Flux.defer(() -> {
                Lines lines = new Lines(authorization);
                return JdkFlowAdapter.flowPublisherToFlux(raw)
                        .map(lines::add)
                        .concatWith(Flux.defer(() -> Flux.just(lines.rest())))
                        .filter(buffers -> !buffers.isEmpty());
            }));
        }

        @Override
        public int statusCode() {
            return response.statusCode();
        }

        @Override
        public HttpRequest request() {
            return response.request();
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return headers;
        }

        @Override
        public T body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return response.sslSession();
        }

        @Override
        public URI uri() {
            return response.uri();
        }

        @Override
        public Version version() {
            return response.version();
        }
    }

    /**
     * Passes a body on in whole lines, so that no secret is cut in two. Neither can hold a line
     * break. Each byte is handled as one character, which leaves other text as it is.
     */
    private static final class Lines {

        private final Authorization authorization;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        Lines(Authorization authorization) {
            this.authorization = authorization;
        }

        List<ByteBuffer> add(List<ByteBuffer> buffers) {
            int complete = 0;
            for (ByteBuffer buffer : buffers) {
                while (buffer.hasRemaining()) {
                    byte next = buffer.get();
                    pending.write(next);
                    if (next == '\n' || next == '\r') {
                        complete = pending.size();
                    }
                }
            }
            if (pending.size() - complete > LONGEST_LINE) {
                throw new IllegalStateException("The server's answer is too long");
            }
            return take(complete);
        }

        List<ByteBuffer> rest() {
            return take(pending.size());
        }

        private List<ByteBuffer> take(int length) {
            if (length == 0) {
                return List.of();
            }
            byte[] all = pending.toByteArray();
            pending.reset();
            pending.write(all, length, all.length - length);
            String text = new String(all, 0, length, StandardCharsets.ISO_8859_1);
            return List.of(ByteBuffer.wrap(authorization.redactStructure(text)
                    .getBytes(StandardCharsets.ISO_8859_1)));
        }
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return client.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return client.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return client.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return client.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return client.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return client.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return client.authenticator();
    }

    @Override
    public Version version() {
        return client.version();
    }

    @Override
    public Optional<Executor> executor() {
        return client.executor();
    }

    /** Builds the client above. The SDK sets its timeout on the builder it is given. */
    private record Builder(HttpClient.Builder builder, Authorization authorization)
            implements HttpClient.Builder {

        @Override
        public HttpClient.Builder cookieHandler(CookieHandler value) {
            builder.cookieHandler(value);
            return this;
        }

        @Override
        public HttpClient.Builder connectTimeout(Duration value) {
            builder.connectTimeout(value);
            return this;
        }

        @Override
        public HttpClient.Builder sslContext(SSLContext value) {
            builder.sslContext(value);
            return this;
        }

        @Override
        public HttpClient.Builder sslParameters(SSLParameters value) {
            builder.sslParameters(value);
            return this;
        }

        @Override
        public HttpClient.Builder executor(Executor value) {
            builder.executor(value);
            return this;
        }

        @Override
        public HttpClient.Builder followRedirects(Redirect value) {
            builder.followRedirects(value);
            return this;
        }

        @Override
        public HttpClient.Builder version(Version value) {
            builder.version(value);
            return this;
        }

        @Override
        public HttpClient.Builder priority(int value) {
            builder.priority(value);
            return this;
        }

        @Override
        public HttpClient.Builder proxy(ProxySelector value) {
            builder.proxy(value);
            return this;
        }

        @Override
        public HttpClient.Builder authenticator(Authenticator value) {
            builder.authenticator(value);
            return this;
        }

        @Override
        public HttpClient build() {
            return new RedactingHttpClient(builder.build(), authorization);
        }
    }
}
