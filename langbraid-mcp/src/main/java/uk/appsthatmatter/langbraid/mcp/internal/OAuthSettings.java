// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * How to get access tokens with OAuth client credentials.
 *
 * @param resource the server the tokens are for, or null to leave it out of the request
 * @param defaultResource whether {@code resource} is still to be set to the server's address
 * @param secretInBody whether the client's ID and secret go in the form instead of a header
 */
public record OAuthSettings(URI tokenEndpoint, String clientId, String clientSecret,
        List<String> scopes, String resource, boolean defaultResource, boolean secretInBody) {

    /** @throws IllegalArgumentException if others could read the secret on its way */
    public OAuthSettings {
        Objects.requireNonNull(tokenEndpoint, "tokenEndpoint");
        if (Objects.requireNonNull(clientId, "clientId").isBlank()) {
            throw new IllegalArgumentException("The client ID is blank");
        }
        if (Objects.requireNonNull(clientSecret, "clientSecret").isBlank()) {
            throw new IllegalArgumentException("The client secret is blank");
        }
        if (!Authorization.isSafeFor(tokenEndpoint) || tokenEndpoint.getHost() == null) {
            throw new IllegalArgumentException("A token endpoint needs https, or http to"
                    + " localhost, but it is " + Addresses.shown(tokenEndpoint));
        }
        if (tokenEndpoint.getRawUserInfo() != null || tokenEndpoint.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "A token endpoint can't have user information or a fragment");
        }
        scopes = List.copyOf(scopes);
    }

    /** Asks for tokens for this server, unless the application chose otherwise. */
    public OAuthSettings forServer(URI server) {
        return !defaultResource ? this : new OAuthSettings(tokenEndpoint, clientId, clientSecret,
                scopes, Addresses.shown(server), false, secretInBody);
    }

    /** Tells apart settings that could give different tokens. It holds the secret. */
    String identity() {
        StringBuilder result = new StringBuilder();
        List.of(tokenEndpoint.toString(), clientId, clientSecret, String.join(" ", scopes),
                String.valueOf(resource), String.valueOf(secretInBody))
                .forEach(part -> result.append(part.length()).append(':').append(part));
        return result.toString();
    }

    @Override
    public String toString() {
        return "OAuthClient[" + Addresses.shown(tokenEndpoint) + ", " + clientId
                + ", secret=[redacted]]";
    }
}
