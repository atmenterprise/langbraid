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

    /**
     * Checks that the server still answers and still knows the session. An answer that is an
     * error is an answer.
     */
    default void ping() {
        listTools();
    }

    default List<ListedPrompt> listPrompts() {
        return List.of();
    }

    default Text readResource(String uri) {
        throw new UnsupportedOperationException("Resources aren't supported");
    }

    default Text getPrompt(String name, Map<String, String> arguments) {
        throw new UnsupportedOperationException("Prompts aren't supported");
    }

    @Override
    void close();

    /** A prompt as the server describes it. */
    record ListedPrompt(String name, String description, List<Argument> arguments) {

        public ListedPrompt {
            Objects.requireNonNull(name, "name");
            description = description == null ? "" : description;
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
        }

        /** One value that the prompt takes. */
        public record Argument(String name, String description, boolean required) {

            public Argument {
                Objects.requireNonNull(name, "name");
                description = description == null ? "" : description;
            }
        }
    }

    /** @param complete whether everything was text; other content is only named */
    record Text(String text, boolean complete) {}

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
                if (authorization.isPresent()) {
                    Authorization.checkSafeFor(uri);
                }
            }

            public Http(URI uri) {
                this(uri, Authorization.NONE);
            }

            /** Leaves out the query, which may hold a secret. */
            @Override
            public String toString() {
                return "Http[uri=" + Addresses.shown(uri) + ", authorization=" + authorization
                        + "]";
            }
        }
    }
}
