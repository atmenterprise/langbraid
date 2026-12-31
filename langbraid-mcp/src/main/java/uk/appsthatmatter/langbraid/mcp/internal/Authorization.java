// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code Authorization} header sent on every request of one connection, or
 * {@link #NONE}. It also takes the header's value out of what comes back, because a server
 * may repeat what it was sent, and results and errors are journalled.
 */
public final class Authorization {

    public static final String HEADER = "Authorization";

    /** Sends no header. */
    public static final Authorization NONE = new Authorization(null);

    private static final String REDACTED = "[redacted]";
    private static final int LONGEST_BODY = 500;

    /** Shorter secrets are only replaced as whole words, so that other text stays intact. */
    private static final int DISTINCTIVE = 16;
    /** The value of a parameter, as in {@code Token token="<value>"}. */
    private static final Pattern PARAMETER = Pattern.compile("=\\s*\"?([^\",\\s=]{8,})");

    private final String value;
    /** The whole value first, then its credentials alone. Empty if there is no header. */
    private final Set<String> secrets;

    private Authorization(String value) {
        this.value = value;
        this.secrets = value == null ? Set.of() : secrets(value.strip());
    }

    private static Set<String> secrets(String whole) {
        String credentials = credentials(whole);
        Set<String> found = new LinkedHashSet<>(List.of(whole, credentials));
        PARAMETER.matcher(credentials).results().forEach(match -> found.add(match.group(1)));
        return found;
    }

    private static String credentials(String whole) {
        return whole.substring(whole.indexOf(' ') + 1).strip();
    }

    /**
     * @param value the header's value, such as {@code Bearer <token>}
     * @throws IllegalArgumentException if a header can't hold the value. The message doesn't
     *         repeat it.
     */
    public static Authorization of(String value) {
        Objects.requireNonNull(value, "The authorization header");
        if (value.isBlank()) {
            throw new IllegalArgumentException("The authorization header is blank");
        }
        // The HTTP client would refuse these too, but would quote the value.
        if (!value.chars().allMatch(c -> c >= ' ' && c <= '~')) {
            throw new IllegalArgumentException("The authorization header may hold only"
                    + " printable ASCII characters, without line breaks");
        }
        if (credentials(value.strip()).equals("null")) {
            throw new IllegalArgumentException("The authorization header's credentials are"
                    + " \"null\". Is a setting or environment variable missing?");
        }
        return new Authorization(value);
    }

    public boolean isPresent() {
        return value != null;
    }

    /** The secret itself, only for the request that sends it. */
    String value() {
        return value;
    }

    /** Whether the header can be sent there unread: over TLS, or without leaving the machine. */
    static boolean isSafeFor(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
                || "http".equalsIgnoreCase(uri.getScheme()) && isLoopback(uri.getHost());
    }

    /** Never looks a name up, since the answer could change before the request is sent. */
    private static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        if (host.startsWith("[")) {
            try {
                return InetAddress.getByName(host).isLoopbackAddress();
            } catch (UnknownHostException e) {
                return false;
            }
        }
        return host.equalsIgnoreCase("localhost") || host.matches("127(\\.\\d{1,3}){3}");
    }

    String redact(String text) {
        if (text == null || secrets.isEmpty()) {
            return text;
        }
        StringBuilder result = new StringBuilder(text.length());
        int at = 0;
        while (at < text.length()) {
            int end = endOfSecret(text, at);
            if (end > at) {
                result.append(REDACTED);
                at = end;
            } else {
                result.append(text.charAt(at++));
            }
        }
        return result.toString();
    }

    /** Where a secret that starts here ends, or -1 if none does. */
    private int endOfSecret(String text, int start) {
        for (String secret : secrets) {
            int end = endOf(secret, text, start);
            if (end >= 0 && (secret.length() >= DISTINCTIVE
                    || !isWord(text, start - 1) && !isWord(text, end))) {
                return end;
            }
        }
        return -1;
    }

    /** Matches the secret as it is, and as any JSON writer may escape it. */
    private static int endOf(String secret, String text, int start) {
        int at = start;
        for (int i = 0; i < secret.length(); i++) {
            char c = secret.charAt(i);
            if (text.startsWith("\\u", at)
                    && text.regionMatches(true, at + 2, String.format("%04x", (int) c), 0, 4)) {
                at += 6;
            } else if (at < text.length() && text.charAt(at) == c) {
                // A backslash of the secret itself is doubled in JSON.
                at += c == '\\' && text.startsWith("\\\\", at) ? 2 : 1;
            } else if (at + 1 < text.length() && text.charAt(at) == '\\'
                    && text.charAt(at + 1) == c) {
                at += 2;
            } else {
                return -1;
            }
        }
        return at;
    }

    private static boolean isWord(String text, int at) {
        return at >= 0 && at < text.length() && Character.isLetterOrDigit(text.charAt(at));
    }

    /**
     * Reads JSON from the server with the header's value taken out of every string. The SDK
     * gets only the result, so its own logs don't hold the value either.
     */
    public ObjectMapper reader() {
        ObjectMapper mapper = new ObjectMapper();
        if (isPresent()) {
            mapper.registerModule(new SimpleModule().addDeserializer(
                    String.class, new RedactingDeserializer(this)));
        }
        return mapper;
    }

    /**
     * The same failure without the header's value. The SDK's own exceptions can hold the
     * request's headers, so none of them is kept, only their names, messages and stack traces.
     */
    public RuntimeException redact(RuntimeException failure) {
        return isPresent() ? copy(failure) : failure;
    }

    private RedactedException copy(Throwable failure) {
        Throwable cause = failure.getCause();
        RedactedException cleanCause = cause == null ? null : copy(cause);
        String message = message(failure);
        if (message != null && cause != null && cause.getMessage() != null
                && !cause.getMessage().isEmpty()) {
            // A wrapper often repeats its cause's message, which may hold part of the value.
            message = message.replace(
                    cause.getMessage(), String.valueOf(cleanCause.getMessage()));
        }
        String name = failure instanceof RedactedException redacted
                ? redacted.original
                : failure.getClass().getName();
        return new RedactedException(
                name, redact(message), cleanCause, failure.getStackTrace());
    }

    private String message(Throwable failure) {
        if (failure instanceof McpHttpStatusException status) {
            // Its own message may cut the body short in the middle of the value.
            String body = redact(status.body());
            return "HTTP " + status.statusCode() + " from " + status.uri()
                    + (body.isEmpty() ? "" : ": " + (body.length() > LONGEST_BODY
                            ? body.substring(0, LONGEST_BODY) + "..."
                            : body));
        }
        return failure.getMessage();
    }

    @Override
    public String toString() {
        return isPresent() ? REDACTED : "none";
    }

    private static final class RedactingDeserializer extends StdScalarDeserializer<String> {

        private static final long serialVersionUID = 1L;

        private final transient Authorization authorization;

        RedactingDeserializer(Authorization authorization) {
            super(String.class);
            this.authorization = authorization;
        }

        @Override
        public String deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            return authorization.redact(
                    StringDeserializer.instance.deserialize(parser, context));
        }
    }

    /** Stands in for an exception that may have held the header's value. */
    private static final class RedactedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String original;

        RedactedException(String original, String message, RedactedException cause,
                StackTraceElement[] stackTrace) {
            super(message, cause);
            this.original = original;
            setStackTrace(stackTrace);
        }

        @Override
        public String toString() {
            return getMessage() == null ? original : original + ": " + getMessage();
        }
    }
}
