// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A connection to one MCP server, through whichever SDK client it supports. */
public interface McpConnection extends AutoCloseable {

    /** The MCP revision the client and server agreed on. */
    String protocolVersion();

    List<ListedTool> listTools();

    /** @param meta the request's {@code _meta}, such as trace context; empty for none */
    CallResult call(String tool, Map<String, Object> arguments, Map<String, Object> meta);

    @Override
    void close();

    /** A tool as the server describes it. Its own hints about effects are not kept. */
    record ListedTool(String name, String description, Map<String, Object> inputSchema) {

        public ListedTool {
            Objects.requireNonNull(name, "name");
            description = description == null ? "" : description;
            inputSchema = inputSchema == null ? Map.of("type", "object") : inputSchema;
        }
    }

    /** @param text the text of the result's content, joined */
    record CallResult(String text, boolean error) {}

    /** Where a server is. */
    sealed interface Address {

        /** A server started as a child process, which speaks MCP on its standard streams. */
        record Stdio(List<String> command, Map<String, String> environment) implements Address {

            public Stdio {
                command = List.copyOf(command);
                environment = Map.copyOf(environment);
                if (command.isEmpty()) {
                    throw new IllegalArgumentException("The command is empty");
                }
            }
        }

        /** A server reached over streamable HTTP. */
        record Http(URI uri, Authorization authorization) implements Address {

            /** @throws IllegalArgumentException if others could read the header on its way */
            public Http {
                Objects.requireNonNull(uri, "uri");
                Objects.requireNonNull(authorization, "authorization");
                if (authorization.isPresent() && !Authorization.isSafeFor(uri)) {
                    throw new IllegalArgumentException("An authorization header needs https,"
                            + " or http to localhost, but the server is at "
                            + uri.getScheme() + "://" + uri.getHost());
                }
            }

            public Http(URI uri) {
                this(uri, Authorization.NONE);
            }
        }
    }
}
