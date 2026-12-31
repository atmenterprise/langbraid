// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * The access tokens of one OAuth client, got with its credentials. A token is kept until shortly
 * before it expires, or until a server refuses it. Only one request for a token is made at a
 * time.
 */
final class AccessTokens {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LARGEST_ANSWER = 256 * 1024;
    private static final Duration LONGEST_MARGIN = Duration.ofSeconds(60);
    private static final Duration NO_EXPIRY = Duration.ofDays(3650);
    private static final Duration RETRY_AFTER = Duration.ofSeconds(5);
    /** Requests sent with these may still be answered, and the answer may repeat them. */
    private static final int REMEMBERED = 4;
    /** Only these are repeated in errors: a server's own text could hold the secret. */
    private static final Set<String> ERRORS = Set.of("invalid_request", "invalid_client",
            "invalid_grant", "unauthorized_client", "unsupported_grant_type", "invalid_scope",
            "invalid_target");

    private final OAuthSettings settings;
    private final HttpClient http;
    private final Duration timeout;
    private final Set<String> clientSecrets;
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<String> recent = new ArrayDeque<>();
    private volatile Set<String> secrets;
    private volatile Token current;

    AccessTokens(OAuthSettings settings, HttpClient http, Duration timeout) {
        this.settings = settings;
        this.http = http;
        this.timeout = timeout;
        this.clientSecrets = Set.copyOf(List.of(
                settings.clientSecret(), form(settings.clientSecret()), basic()));
        this.secrets = clientSecrets;
    }

    /** Everything that must not be repeated: the client's secret and its latest tokens. */
    Set<String> secrets() {
        return secrets;
    }

    /** The header to send now, with a new token if the last one is about to expire. */
    String header() {
        Token token = current;
        if (token != null && System.nanoTime() - token.refreshAt() < 0) {
            return token.header();
        }
        lock.lock();
        try {
            token = current;
            if (token != null && System.nanoTime() - token.refreshAt() < 0) {
                return token.header();
            }
            try {
                return fetch().header();
            } catch (RuntimeException e) {
                long now = System.nanoTime();
                if (token == null || now - token.expiresAt() >= 0) {
                    throw e;
                }
                current = new Token(token.header(), now + RETRY_AFTER.toNanos(),
                        token.expiresAt());
                return token.header();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Told that a server refused a header.
     *
     * @return whether there is another one to try
     */
    boolean refused(String header) {
        lock.lock();
        try {
            Token token = current;
            if (token != null && !token.header().equals(header)) {
                // Another request has replaced it already.
                return true;
            }
            current = null;
            return !fetch().header().equals(header);
        } finally {
            lock.unlock();
        }
    }

    private Token fetch() {
        long asked = System.nanoTime();
        JsonNode answer = ask();
        String type = answer.path("token_type").asText("Bearer");
        if (!type.equalsIgnoreCase("Bearer")) {
            throw failure("gave a token that isn't a bearer token");
        }
        String value = answer.path("access_token").asText("");
        if (value.isBlank()) {
            throw failure("gave no access token");
        }
        String header = "Bearer " + value;
        try {
            Authorization.of(header);
        } catch (IllegalArgumentException e) {
            throw failure("gave a token that a header can't hold");
        }
        recent.addFirst(value);
        if (recent.size() > REMEMBERED) {
            recent.removeLast();
        }
        // Before anyone can send it.
        Set<String> hidden = new LinkedHashSet<>(clientSecrets);
        hidden.addAll(recent);
        secrets = Set.copyOf(hidden);

        long seconds = answer.path("expires_in").asLong(-1);
        Duration lifetime = seconds < 0 || seconds > NO_EXPIRY.toSeconds()
                ? NO_EXPIRY
                : Duration.ofSeconds(seconds);
        Duration margin = lifetime.dividedBy(5);
        if (margin.compareTo(LONGEST_MARGIN) > 0) {
            margin = LONGEST_MARGIN;
        }
        Token token = new Token(header, asked + lifetime.minus(margin).toNanos(),
                asked + lifetime.toNanos());
        current = token;
        return token;
    }

    private JsonNode ask() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("grant_type", "client_credentials");
        if (!settings.scopes().isEmpty()) {
            fields.put("scope", String.join(" ", settings.scopes()));
        }
        if (settings.resource() != null) {
            fields.put("resource", settings.resource());
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(settings.tokenEndpoint())
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json");
        if (settings.secretInBody()) {
            fields.put("client_id", settings.clientId());
            fields.put("client_secret", settings.clientSecret());
        } else {
            request.header(Authorization.HEADER, "Basic " + basic());
        }
        String body = fields.entrySet().stream()
                .map(field -> form(field.getKey()) + "=" + form(field.getValue()))
                .collect(Collectors.joining("&"));
        try {
            HttpResponse<byte[]> response = send(
                    request.POST(HttpRequest.BodyPublishers.ofString(body)).build());
            JsonNode answer = read(response.body());
            if (response.statusCode() != 200) {
                String error = answer.path("error").asText();
                throw failure("answered HTTP " + response.statusCode()
                        + (ERRORS.contains(error) ? " (" + error + ")" : ""));
            }
            return answer;
        } catch (IOException e) {
            // Only the kind of failure: its message isn't ours, and could quote the request.
            throw failure("can't be reached (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("wasn't waited for, because the thread was interrupted");
        }
    }

    /** The request's own timeout ends with the headers, so this one covers the body too. */
    private HttpResponse<byte[]> send(HttpRequest request)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> sent =
                http.sendAsync(request, headers -> new BoundedBody(LARGEST_ANSWER));
        try {
            return sent.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException failure
                    ? failure
                    : new IOException(e.getCause());
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("No answer in time");
        } finally {
            sent.cancel(true);
        }
    }

    private static JsonNode read(byte[] bytes) {
        try {
            JsonNode answer = JSON.readTree(bytes);
            return answer == null ? JSON.createObjectNode() : answer;
        } catch (IOException e) {
            // The parser's message quotes what it read.
            return JSON.createObjectNode();
        }
    }

    /** Without a token, the request that needs it is never sent. */
    private NotSentException failure(String what) {
        return new NotSentException("The token endpoint "
                + Addresses.shown(settings.tokenEndpoint()) + " " + what, null, false);
    }

    private String basic() {
        return Base64.getEncoder().encodeToString(
                (form(settings.clientId()) + ":" + form(settings.clientSecret()))
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Times are those of {@link System#nanoTime()}. */
    private record Token(String header, long refreshAt, long expiresAt) {

        @Override
        public String toString() {
            return "[redacted]";
        }
    }
}
