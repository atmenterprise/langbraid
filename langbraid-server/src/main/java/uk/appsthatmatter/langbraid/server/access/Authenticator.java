// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.function.Function;

/**
 * Says who made a request. The server never takes a user from a request body, so the user that
 * this returns is the one recorded as starting a run or deciding on a call. The run works for the
 * user who started it: its tools read them from {@code user()} of their context.
 *
 * <p>An application with several customers also says which one the user belongs to, with
 * {@link #callers} or {@link #bearerCallers}, or by implementing {@link #identify}. The tenant is
 * part of who owns a run or conversation, and the run's tools read it from {@code tenant()}:
 *
 * <pre>{@code
 * Authenticator.bearerCallers(token -> {
 *     Session session = sessions.find(token);
 *     return session == null ? null : new Caller(session.user(), session.customer());
 * })
 * }</pre>
 */
@FunctionalInterface
public interface Authenticator {

    /** Returns the user who made the request, or null if it isn't authenticated. */
    String authenticate(Request request);

    /**
     * Returns who made the request, or null if it isn't authenticated. This is what a server
     * calls. By default it is the user that {@link #authenticate} returns, without a tenant.
     *
     * <p>Take the tenant from what was authenticated, such as a token. Don't trust a header that
     * any client can set.
     */
    default Caller identify(Request request) {
        String user = authenticate(request);
        return user == null || user.isBlank() ? null : new Caller(user);
    }

    /**
     * Makes an authenticator that also says which tenant a user belongs to.
     *
     * @param callers returns who made a request, or null if it isn't authenticated
     */
    static Authenticator callers(Function<Request, Caller> callers) {
        return new Authenticator() {
            @Override
            public String authenticate(Request request) {
                Caller caller = identify(request);
                return caller == null ? null : caller.user();
            }

            @Override
            public Caller identify(Request request) {
                return callers.apply(request);
            }
        };
    }

    /**
     * Reads a bearer token and asks the application who it belongs to, and in which tenant.
     *
     * @param callers returns the caller a token belongs to, or null if none
     */
    static Authenticator bearerCallers(Function<String, Caller> callers) {
        return callers(request -> {
            String token = request.bearerToken();
            return token == null ? null : callers.apply(token);
        });
    }

    /**
     * Reads a bearer token and asks the application who it belongs to.
     *
     * @param users returns the user a token belongs to, or null if none
     */
    static Authenticator bearer(Function<String, String> users) {
        return request -> {
            String token = request.bearerToken();
            return token == null ? null : users.apply(token);
        };
    }

    /**
     * Accepts fixed bearer tokens, compared in constant time. For tests and small deployments;
     * most applications check tokens with their identity provider.
     *
     * @param users each token and the user it belongs to
     */
    static Authenticator tokens(Map<String, String> users) {
        Map<String, String> copy = Map.copyOf(users);
        return bearer(token -> {
            byte[] given = token.getBytes(StandardCharsets.UTF_8);
            String found = null;
            for (Map.Entry<String, String> entry : copy.entrySet()) {
                if (MessageDigest.isEqual(given, entry.getKey().getBytes(StandardCharsets.UTF_8))) {
                    found = entry.getValue();
                }
            }
            return found;
        });
    }
}
