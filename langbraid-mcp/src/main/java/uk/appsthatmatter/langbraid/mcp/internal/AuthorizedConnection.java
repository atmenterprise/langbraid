// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A connection that sends a secret, in an authorization header or in the server's address, which
 * never comes back out of it. Results are read with {@link Authorization#reader()}; this covers
 * failures, which the SDK can build from a response's raw body.
 */
public final class AuthorizedConnection implements McpConnection {

    private final McpConnection connection;
    private final Authorization authorization;

    public AuthorizedConnection(McpConnection connection, Authorization authorization) {
        this.connection = connection;
        this.authorization = authorization;
    }

    @Override
    public String protocolVersion() {
        return connection.protocolVersion();
    }

    @Override
    public List<ListedTool> listTools() {
        return redacting(connection::listTools);
    }

    @Override
    public CallResult call(String tool, Map<String, Object> arguments, Map<String, Object> meta) {
        return redacting(() -> connection.call(tool, arguments, meta));
    }

    @Override
    public void ping() {
        redacting(() -> {
            connection.ping();
            return null;
        });
    }

    @Override
    public List<ListedPrompt> listPrompts() {
        return redacting(connection::listPrompts);
    }

    @Override
    public Text readResource(String uri) {
        return redacting(() -> connection.readResource(uri));
    }

    @Override
    public Text getPrompt(String name, Map<String, String> arguments) {
        return redacting(() -> connection.getPrompt(name, arguments));
    }

    @Override
    public void close() {
        redacting(() -> {
            connection.close();
            return null;
        });
    }

    private <T> T redacting(Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            throw authorization.redact(e);
        }
    }
}
