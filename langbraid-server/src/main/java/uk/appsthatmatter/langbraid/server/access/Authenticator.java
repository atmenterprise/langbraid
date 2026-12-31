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
 * user who started it: its tools read them from {@code user()} of their context. The server sets no
 * tenant.
 */
@FunctionalInterface
public interface Authenticator {

    /** Returns the user who made the request, or null if it isn't authenticated. */
    String authenticate(Request request);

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
