// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.client.McpResponseLostException;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import io.modelcontextprotocol.modern.client.transport.McpHttpStatusException;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpTransportException;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** What a failed request says about the request, and about the connection it was sent on. */
enum Outcome {

    /** The server answered with an error. The connection works. */
    ANSWERED,

    /**
     * The server answered HTTP 400. It refused the request, but some servers also say this if
     * they no longer know the session, so the connection has to be checked.
     */
    BAD_REQUEST,

    /** The client couldn't make the request, and trying again at once wouldn't help. */
    NOT_TRIED,

    /** The server never acted on the request, because it couldn't be reached. */
    NOT_SENT,

    /** The server refused the request because it no longer knows the session. */
    SESSION_LOST,

    /** The time ran out. The server may have acted, or may still be acting. */
    TIMED_OUT,

    /** The answer was lost, or the server failed. It may have acted on the request. */
    UNKNOWN;

    private static final Pattern REFUSAL = Pattern.compile("(Received unexpected status code: "
            + "|Bad Request\\. Status code:|Server Not Found\\. Status code:)4\\d\\d\\b");

    /** Reads the failure and its causes. Anything not recognised is {@link #UNKNOWN}. */
    static Outcome of(Throwable failure) {
        Throwable at = failure;
        // Bounded, in case causes form a loop.
        for (int depth = 0; at != null && depth < 20; depth++, at = at.getCause()) {
            Outcome found = recognise(at);
            if (found != null) {
                return found;
            }
        }
        return UNKNOWN;
    }

    private static Outcome recognise(Throwable failure) {
        return switch (failure) {
            case Authorization.RedactedException redacted -> redacted.outcome();
            case NotSentException unsent -> unsent.outcome();
            case McpResponseLostException lost -> UNKNOWN;
            case McpTimeoutException timeout -> TIMED_OUT;
            // A gateway's or a crashing server's answer doesn't say what happened behind it.
            case McpHttpStatusException status -> status.statusCode() >= 500 ? UNKNOWN : ANSWERED;
            case McpTransportException status when isRefusal(status.getMessage()) -> ANSWERED;
            case McpException error -> ANSWERED;
            case McpError error -> ANSWERED;
            case McpHttpClientTransportAuthorizationException refused -> ANSWERED;
            case BadRequestException refused -> BAD_REQUEST;
            // HTTP 404 for a request that carried the session's ID.
            case McpTransportSessionNotFoundException lost -> SESSION_LOST;
            case ConnectException unreachable -> NOT_SENT;
            case HttpConnectTimeoutException unreachable -> NOT_SENT;
            case TimeoutException timeout -> TIMED_OUT;
            // The SDK's stdio client says this before it writes the request.
            case IllegalStateException closed
                    when "The transport is closed".equals(closed.getMessage()) -> NOT_SENT;
            default -> null;
        };
    }

    /** The SDK's standard client gives an HTTP status only in the message. */
    private static boolean isRefusal(String message) {
        return message != null && REFUSAL.matcher(message).lookingAt();
    }

    /** Whether the server certainly didn't act, so that any request can be sent again. */
    boolean notProcessed() {
        return this == NOT_SENT || this == SESSION_LOST;
    }
}
