// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import uk.appsthatmatter.langbraid.mcp.internal.OAuthSettings;

/**
 * An OAuth client that gets access tokens for an MCP server with its own credentials, the
 * {@code client_credentials} grant.
 *
 * <pre>{@code
 * McpServers.builder()
 *         .http("tickets", URI.create("https://tickets.example.com/mcp"))
 *         .oauth("tickets", OAuthClient.of(
 *                 URI.create("https://login.example.com/token"), "support-agent", secret)
 *                 .withScopes("tickets.read"))
 * }</pre>
 *
 * <p>A token is kept in memory until shortly before it expires. If a server refuses one with
 * HTTP 401, a new one is asked for and the request is sent once more. The secret and the tokens
 * aren't written to journals, logs or errors.
 *
 * <p>Flows where a person signs in with a browser aren't supported. An application that holds its
 * users' tokens gives them with
 * {@link McpServers.Builder#authorization(String, java.util.function.Function)}.
 */
public final class OAuthClient {

    private final OAuthSettings settings;

    private OAuthClient(OAuthSettings settings) {
        this.settings = settings;
    }

    /**
     * @param tokenEndpoint must use {@code https}, or be on this machine
     * @throws IllegalArgumentException if the endpoint isn't safe, or a value is blank
     */
    public static OAuthClient of(URI tokenEndpoint, String clientId, String clientSecret) {
        return new OAuthClient(new OAuthSettings(
                tokenEndpoint, clientId, clientSecret, List.of(), null, true, false));
    }

    /** Asks for these scopes. None are asked for unless set. */
    public OAuthClient withScopes(String... scopes) {
        return new OAuthClient(new OAuthSettings(settings.tokenEndpoint(), settings.clientId(),
                settings.clientSecret(), List.of(scopes), settings.resource(),
                settings.defaultResource(), settings.secretInBody()));
    }

    /**
     * Sets the {@code resource} that tokens are asked for. It is the MCP server's address,
     * without its query, unless set.
     */
    public OAuthClient withResource(String value) {
        return resource(Objects.requireNonNull(value, "resource"));
    }

    /** Sends no {@code resource}, for a token endpoint that refuses it. */
    public OAuthClient withoutResource() {
        return resource(null);
    }

    /**
     * Sends the client's ID and secret in the form, for a token endpoint that doesn't accept
     * them in an {@code Authorization} header.
     */
    public OAuthClient withSecretInBody() {
        return new OAuthClient(new OAuthSettings(settings.tokenEndpoint(), settings.clientId(),
                settings.clientSecret(), settings.scopes(), settings.resource(),
                settings.defaultResource(), true));
    }

    private OAuthClient resource(String value) {
        return new OAuthClient(new OAuthSettings(settings.tokenEndpoint(), settings.clientId(),
                settings.clientSecret(), settings.scopes(), value, false,
                settings.secretInBody()));
    }

    OAuthSettings settings(URI server) {
        return settings.forServer(server);
    }

    /** Leaves out the secret. */
    @Override
    public String toString() {
        return settings.toString();
    }
}
