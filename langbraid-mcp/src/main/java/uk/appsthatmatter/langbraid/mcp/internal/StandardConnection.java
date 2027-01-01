// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientTransportAuthorizationErrorHandler;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Speaks the revision that the SDK's standard client negotiates, such as 2025-11-25. */
public final class StandardConnection implements McpConnection {

    private static final int MOST_PAGES = 1000;

    private final McpSyncClient client;
    private final String protocolVersion;

    private StandardConnection(McpSyncClient client, String protocolVersion) {
        this.client = client;
        this.protocolVersion = protocolVersion;
    }

    public static StandardConnection connect(
            Address address, McpJsonMapper json, Duration timeout, String clientVersion) {
        McpClientTransport transport = switch (address) {
            case Address.Stdio stdio -> {
                StdioClientTransport stdioTransport =
                        new StdioClientTransport(ModernConnection.parameters(stdio), json);
                stdioTransport.setStdErrorHandler(line -> { });
                yield stdioTransport;
            }
            case Address.Http http -> new PatientTransport(http(http, json));
        };
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(timeout)
                .initializationTimeout(timeout)
                .clientInfo(McpSchema.Implementation.builder("langbraid", clientVersion).build())
                .build();
        try {
            McpSchema.InitializeResult initialized = client.initialize();
            return new StandardConnection(client, initialized.protocolVersion());
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }

    private static McpClientTransport http(Address.Http http, McpJsonMapper json) {
        URI uri = http.uri();
        String base = uri.getScheme() + "://" + uri.getRawAuthority();
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                ? "/mcp"
                : uri.getRawPath();
        HttpClientStreamableHttpTransport.Builder builder =
                HttpClientStreamableHttpTransport.builder(base)
                        // Absolute, since a path that starts with // would name another host.
                        .endpoint(base + path
                                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()))
                        .jsonMapper(json)
                        .clientBuilder(RedactingHttpClient.builder(http.authorization(), true));
        Authorization authorization = http.authorization();
        if (authorization.isPresent()) {
            // Asking for a token blocks, which the threads of an HTTP client must not.
            builder.addAsyncHttpRequestCustomizer((request, method, endpoint, body, context) ->
                    Mono.fromCallable(() -> request.setHeader(
                                    Authorization.HEADER, authorization.value()))
                            .subscribeOn(Schedulers.boundedElastic()));
            // The SDK sends the request once more if this gives another header.
            builder.authorizationErrorHandler(
                    McpHttpClientTransportAuthorizationErrorHandler.fromSync(
                            (request, response, context) -> authorization.refused(
                                    response.statusCode(), request.headers()
                                            .firstValue(Authorization.HEADER).orElse(""))));
        }
        return builder.build();
    }

    @Override
    public String protocolVersion() {
        return protocolVersion;
    }

    @Override
    public List<ListedTool> listTools() {
        List<ListedTool> tools = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            checkPages(pages++);
            McpSchema.ListToolsResult page = client.listTools(cursor);
            for (McpSchema.Tool tool : page.tools()) {
                tools.add(new ListedTool(tool.name(), tool.description(), tool.inputSchema()));
            }
            cursor = next(cursor, page.nextCursor());
        } while (cursor != null);
        return tools;
    }

    @Override
    public CallResult call(String tool, Map<String, Object> arguments, Map<String, Object> meta) {
        McpSchema.CallToolRequest.Builder request =
                McpSchema.CallToolRequest.builder(tool).arguments(arguments);
        McpSchema.CallToolResult result = client.callTool(
                (meta.isEmpty() ? request : request.meta(meta)).build());
        List<String> parts = new ArrayList<>();
        for (McpSchema.Content content : result.content()) {
            parts.add(content instanceof McpSchema.TextContent text
                    ? text.text()
                    : "[" + content.type() + " content]");
        }
        return new CallResult(String.join("\n", parts), Boolean.TRUE.equals(result.isError()));
    }

    /** @throws IllegalStateException if the server seems to list without end */
    static void checkPages(int page) {
        if (page >= MOST_PAGES) {
            throw new IllegalStateException(
                    "The server's list has more than " + MOST_PAGES + " pages");
        }
    }

    /** Some servers end a list with an empty cursor, or the same one, instead of none. */
    static String next(String cursor, String following) {
        return following == null || following.isEmpty() || following.equals(cursor)
                ? null
                : following;
    }

    @Override
    public void ping() {
        try {
            client.ping();
        } catch (McpError e) {
            // An error is an answer too.
        }
    }

    @Override
    public List<ListedPrompt> listPrompts() {
        List<ListedPrompt> prompts = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            checkPages(pages++);
            McpSchema.ListPromptsResult page = client.listPrompts(cursor);
            for (McpSchema.Prompt prompt : page.prompts()) {
                prompts.add(new ListedPrompt(prompt.name(), prompt.description(),
                        prompt.arguments() == null ? null : prompt.arguments().stream()
                                .map(argument -> new ListedPrompt.Argument(argument.name(),
                                        argument.description(),
                                        Boolean.TRUE.equals(argument.required())))
                                .toList()));
            }
            cursor = next(cursor, page.nextCursor());
        } while (cursor != null);
        return prompts;
    }

    @Override
    public Text readResource(String uri) {
        TextParts parts = new TextParts();
        client.readResource(McpSchema.ReadResourceRequest.builder(uri).build()).contents()
                .forEach(contents -> add(parts, contents));
        return parts.joined("\n");
    }

    @Override
    public Text getPrompt(String name, Map<String, String> arguments) {
        List<McpSchema.PromptMessage> messages = client.getPrompt(McpSchema.GetPromptRequest
                .builder(name).arguments(Map.copyOf(arguments)).build()).messages();
        TextParts parts = new TextParts();
        for (McpSchema.PromptMessage message : messages) {
            parts.speaker(messages.size() > 1 ? message.role().name() : null);
            switch (message.content()) {
                case McpSchema.TextContent text -> parts.text(text.text());
                case McpSchema.EmbeddedResource embedded -> add(parts, embedded.resource());
                default -> parts.other(message.content().type());
            }
        }
        return parts.joined("\n\n");
    }

    private static void add(TextParts parts, McpSchema.ResourceContents contents) {
        if (contents instanceof McpSchema.TextResourceContents text) {
            parts.text(text.text());
        } else {
            parts.other(contents.mimeType());
        }
    }

    @Override
    public void close() {
        client.closeGracefully();
    }
}
