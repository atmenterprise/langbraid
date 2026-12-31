// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code Authorization} header sent on every request of one connection, or
 * {@link #NONE}. The header is fixed, or holds an access token that is replaced in time. This
 * also takes the header's value, and any secret in the server's address, out of what comes back,
 * because a server may repeat what it was sent, and results and errors are journalled.
 */
public final class Authorization {

    public static final String HEADER = "Authorization";

    /** Sends no header. */
    public static final Authorization NONE = new Authorization(null, null, null);

    /** Stands where a secret was. */
    public static final String REDACTED = "[redacted]";
    private static final int LONGEST_BODY = 500;

    /** Shorter secrets are only replaced as whole words, so that other text stays intact. */
    private static final int DISTINCTIVE = 16;
    /** Shorter parts of a header or address are too likely to appear in other text. */
    private static final int SHORTEST = 8;
    /** The name and value of a parameter, as in {@code Token token="<value>"}. */
    private static final Pattern PARAMETER =
            // From the start of a name only, or a long header would take very long.
            Pattern.compile("(?<![^\",\\s=])([^\",\\s=]*+)\\s*+=\\s*+\"?([^\",\\s=]{"
                    + SHORTEST + ",})");
    /** Parameters with such names hold secrets, even if the value looks like a word. */
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(token|key|secret|pass|pwd|auth|cred|sig|response|code|jwt|session).*");
    /** Ordinary words, or a date. Letters in mixed case are more likely to be encoded. */
    private static final Pattern WORDS = Pattern.compile("\\d{4}-\\d\\d-\\d\\d|"
            + "([A-Z]?[a-z]+|[A-Z]+)([-_.:/]([A-Z]?[a-z]+|[A-Z]+))*");

    private final String value;
    /** Where the header comes from if it changes, or null. */
    private final AccessTokens tokens;
    /** The address of the server, whose query may hold a secret too, or null. */
    private final URI address;
    /** The fixed secrets: the whole header, its credentials alone, and those of the address. */
    private final List<String> secrets;

    private Authorization(String value, AccessTokens tokens, URI address) {
        this.value = value;
        this.tokens = tokens;
        this.address = address;
        Set<String> found = new LinkedHashSet<>();
        if (value != null) {
            found.addAll(secrets(value.strip()));
        }
        if (address != null) {
            found.addAll(secretsIn(address));
        }
        this.secrets = longestFirst(found);
    }

    /**
     * The parts of the query that look secret or whose names do, as in a header. Others, such as
     * {@code tools=search_tickets}, may be needed in what the server sends.
     */
    private static Set<String> secretsIn(URI address) {
        Set<String> found = new LinkedHashSet<>();
        String query = address.getRawQuery();
        if (query != null) {
            for (String parameter : query.split("&")) {
                int equals = parameter.indexOf('=');
                String name = equals < 0 ? "" : parameter.substring(0, equals);
                String raw = parameter.substring(equals + 1);
                String value = decoded(raw);
                if (SECRET_NAME.matcher(name).matches()
                        || value.length() >= DISTINCTIVE && !WORDS.matcher(value).matches()) {
                    found.add(raw);
                    found.add(value);
                }
            }
        }
        if (address.getRawUserInfo() != null) {
            String password = address.getRawUserInfo()
                    .substring(address.getRawUserInfo().indexOf(':') + 1);
            found.add(password);
            found.add(decoded(password));
        }
        found.removeIf(secret -> secret.length() < SHORTEST);
        return found;
    }

    private static String decoded(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    private static Set<String> secrets(String whole) {
        String credentials = credentials(whole);
        Set<String> found = new LinkedHashSet<>(List.of(whole, credentials));
        PARAMETER.matcher(credentials).results()
                .filter(match -> isSecret(match.group(1), match.group(2)))
                .forEach(match -> found.add(match.group(2)));
        return found;
    }

    /**
     * Whether a parameter's value is taken out wherever it appears. In doubt it is. Only a value
     * that looks like an ordinary word, such as {@code env="production"}, is left alone, unless
     * it is long or its name says that it is a secret: tool schemas and results may use the
     * word too, and would be spoilt. The header as a whole is always taken out.
     */
    private static boolean isSecret(String name, String value) {
        return value.length() >= DISTINCTIVE
                || SECRET_NAME.matcher(name).matches()
                || !WORDS.matcher(value).matches();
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
        return new Authorization(value, null, null);
    }

    /** A header whose token is replaced when it expires or is refused. */
    static Authorization of(AccessTokens tokens) {
        return new Authorization(null, tokens, null);
    }

    /** The same header, for a server whose address may hold a secret in its query. */
    public Authorization at(URI server) {
        return server.getRawQuery() == null && server.getRawUserInfo() == null
                ? this
                : new Authorization(value, tokens, server);
    }

    public boolean isPresent() {
        return value != null || tokens != null;
    }

    /** Whether anything has to be kept out of results and errors. */
    public boolean hidesSomething() {
        return isPresent() || address != null;
    }

    /** The secret itself, only for the request that sends it. This may ask for a new token. */
    String value() {
        return tokens == null ? value : tokens.header();
    }

    /**
     * Told that the server refused a request.
     *
     * @param sent the header it was sent with
     * @return whether the request should be sent again, with another header
     */
    boolean refused(int status, String sent) {
        return tokens != null && status == 401 && tokens.refused(sent);
    }

    /** @throws IllegalArgumentException if others could read a header sent there */
    public static void checkSafeFor(URI uri) {
        if (!isSafeFor(uri)) {
            throw new IllegalArgumentException("An authorization header needs https, or http to"
                    + " localhost, but the server is at " + uri.getScheme() + "://"
                    + uri.getHost());
        }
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
        return redact(text, hidden());
    }

    /**
     * For field names and whole messages. A credential that is only a short word or number, such
     * as {@code Bearer dev}, stays in them, since the protocol and the tools' schemas could use
     * the same word, and wouldn't work without it.
     */
    String redactStructure(String text) {
        return redact(text, hidden().stream()
                .filter(secret -> secret.length() >= DISTINCTIVE
                        || !WORDS.matcher(secret).matches()
                        && !secret.chars().allMatch(Character::isDigit))
                .toList());
    }

    private static String redact(String text, List<String> hidden) {
        if (text == null || hidden.isEmpty()) {
            return text;
        }
        StringBuilder result = new StringBuilder(text.length());
        int at = 0;
        while (at < text.length()) {
            int end = endOfSecret(hidden, text, at);
            if (end > at) {
                result.append(REDACTED);
                at = end;
            } else {
                result.append(text.charAt(at++));
            }
        }
        return result.toString();
    }

    /** Everything to take out now, the longest first, since one may start with another. */
    private List<String> hidden() {
        if (tokens == null) {
            return secrets;
        }
        Set<String> all = new LinkedHashSet<>(secrets);
        all.addAll(tokens.secrets());
        return longestFirst(all);
    }

    private static List<String> longestFirst(Set<String> values) {
        return values.stream()
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    /** Where a secret that starts here ends, or -1 if none does. */
    private static int endOfSecret(List<String> hidden, String text, int start) {
        for (String secret : hidden) {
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
     * Reads JSON from the server with the header's value taken out of every string and field
     * name. The SDK gets only the result, so its own logs don't hold the value either.
     */
    public ObjectMapper reader() {
        return hidesSomething()
                ? new ObjectMapper(new RedactingJsonFactory(this))
                : new ObjectMapper();
    }

    /**
     * The same failure without the header's value. The SDK's own exceptions can hold the
     * request's headers, so none of them is kept, only their names, messages and stack traces.
     */
    public RuntimeException redact(RuntimeException failure) {
        return hidesSomething() ? copy(failure) : failure;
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
                name, redact(withoutQuery(message)), cleanCause, failure.getStackTrace(),
                Outcome.of(failure));
    }

    /** However short the query is, no error shows it. */
    private String withoutQuery(String message) {
        return message == null || address == null || address.getRawQuery() == null
                ? message
                : message.replace("?" + address.getRawQuery(), "");
    }

    private String message(Throwable failure) {
        if (failure instanceof McpHttpStatusException status) {
            // Its own message may cut the body short in the middle of the value.
            return refusal(status.statusCode(), status.uri(), status.body());
        }
        return failure.getMessage();
    }

    /** Says how a server refused a request, with the start of what it wrote. */
    String refusal(int status, URI uri, String body) {
        String clean = redact(body);
        return "HTTP " + status + " from " + Addresses.shown(uri)
                + (clean.isEmpty() ? "" : ": " + (clean.length() > LONGEST_BODY
                        ? clean.substring(0, LONGEST_BODY) + "..."
                        : clean));
    }

    @Override
    public String toString() {
        return isPresent() ? REDACTED : "none";
    }

    /** Stands in for an exception that may have held the header's value. */
    static final class RedactedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String original;
        private final Outcome outcome;

        RedactedException(String original, String message, RedactedException cause,
                StackTraceElement[] stackTrace, Outcome outcome) {
            super(message, cause);
            this.original = original;
            this.outcome = outcome;
            setStackTrace(stackTrace);
        }

        /** What the original exception said about the request. */
        Outcome outcome() {
            return outcome;
        }

        @Override
        public String toString() {
            return getMessage() == null ? original : original + ": " + getMessage();
        }
    }
}
