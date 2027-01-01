// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpAuthorizationErrorHandler;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Speaks MCP 2026-07-28, through the SDK's {@code modern} client. */
public final class ModernConnection implements McpConnection {

    public static final String REVISION = "2026-07-28";

    private final McpSyncClient client;
    private final AutoCloseable transport;
    private final Duration timeout;

    private ModernConnection(McpSyncClient client, AutoCloseable transport, Duration timeout) {
        this.client = client;
        this.transport = transport;
        this.timeout = timeout;
    }

    /**
     * Connects if the server supports {@value #REVISION}.
     *
     * @return the connection, or null if the server doesn't support the revision
     */
    public static ModernConnection connect(
            Address address, McpJsonMapper json, Duration timeout, String clientVersion) {
        McpClientTransport transport = switch (address) {
            case Address.Stdio stdio -> StdioMcpClientTransport.builder(parameters(stdio))
                    .jsonMapper(json)
                    // Servers write their logs to stderr.
                    .stderrConsumer(line -> { })
                    .start();
            case Address.Http http -> http(http, json);
        };
        AutoCloseable closeable = transport instanceof AutoCloseable c ? c : () -> { };
        try {
            McpSyncClient client = McpClient.sync(transport)
                    .jsonMapper(json)
                    .clientInfo(new McpSchema.Implementation(
                            "langbraid", null, clientVersion, null, null, null))
                    .roundTimeout(timeout)
                    .build();
            if (!client.discover().supportedVersions().contains(REVISION)) {
                closeable.close();
                return null;
            }
            return new ModernConnection(client, closeable, timeout);
        } catch (Exception e) {
            // A server that only speaks older revisions may not answer discovery at all.
            try {
                closeable.close();
            } catch (Exception closing) {
                e.addSuppressed(closing);
            }
            return null;
        }
    }

    private static McpClientTransport http(Address.Http http, McpJsonMapper json) {
        HttpClientMcpTransport.Builder builder = HttpClientMcpTransport.builder(http.uri())
                .jsonMapper(json)
                .clientBuilder(RedactingHttpClient.builder(http.authorization(), false));
        Authorization authorization = http.authorization();
        if (authorization.isPresent()) {
            builder.requestCustomizer(McpHttpRequestCustomizer.fromSync(
                    (request, headers, context) ->
                            headers.set(Authorization.HEADER, authorization.value())));
            // The SDK sends the request once more if this gives another header.
            builder.authorizationErrorHandler(McpHttpAuthorizationErrorHandler.fromSync(
                    (request, response, context) -> authorization.refused(
                            response.statusCode(), request.headers()
                                    .firstValue(Authorization.HEADER).orElse(""))));
        }
        return builder.build();
    }

    static ServerParameters parameters(Address.Stdio stdio) {
        List<String> command = stdio.command();
        return ServerParameters.builder(command.getFirst())
                .args(command.subList(1, command.size()))
                .env(stdio.environment())
                .build();
    }

    @Override
    public String protocolVersion() {
        return REVISION;
    }

    @Override
    public List<ListedTool> listTools() {
        List<ListedTool> tools = new ArrayList<>();
        for (McpSchema.Tool tool : client.listTools().skipCache().callTimeout(timeout).list()
                .tools()) {
            tools.add(new ListedTool(tool.name(), tool.description(), tool.inputSchema()));
        }
        return tools;
    }

    @Override
    public CallResult call(String tool, Map<String, Object> arguments, Map<String, Object> meta) {
        McpSyncClient.ToolSpec call =
                client.tool(definition(tool)).arguments(arguments).callTimeout(timeout);
        McpSchema.CallToolResult result = (meta.isEmpty() ? call : call.meta(meta)).call();
        List<String> parts = new ArrayList<>();
        for (McpSchema.Content content : result.content()) {
            parts.add(content instanceof McpSchema.TextContent text
                    ? text.text()
                    : "[" + content.type() + " content]");
        }
        return new CallResult(String.join("\n", parts), Boolean.TRUE.equals(result.isError()));
    }

    /**
     * The SDK needs a tool's definition to call it. It would look for it itself, but then a
     * failure to list the tools couldn't be told from a failed call.
     */
    private McpSchema.Tool definition(String name) {
        List<McpSchema.Tool> tools;
        try {
            tools = client.listTools().callTimeout(timeout).list().tools();
        } catch (RuntimeException e) {
            Outcome outcome = Outcome.of(e);
            throw new NotSentException("The tools couldn't be listed before the call: "
                    + e.getMessage(), e,
                    outcome != Outcome.ANSWERED && outcome != Outcome.NOT_TRIED);
        }
        return tools.stream().filter(tool -> tool.name().equals(name)).findFirst()
                .orElseThrow(() -> new NotSentException(
                        "The server no longer has a tool named " + name, null, false));
    }

    /** Lists one page of tools, since this revision has no ping and discovery may be cached. */
    @Override
    public void ping() {
        try {
            client.tools().callTimeout(timeout).list();
        } catch (McpException e) {
            // An error is an answer too.
        }
    }

    @Override
    public List<ListedPrompt> listPrompts() {
        List<ListedPrompt> prompts = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            StandardConnection.checkPages(pages++);
            McpSchema.ListPromptsResult page =
                    client.prompts().cursor(cursor).callTimeout(timeout).list();
            for (McpSchema.Prompt prompt : page.prompts()) {
                prompts.add(new ListedPrompt(prompt.name(), prompt.description(),
                        prompt.arguments() == null ? null : prompt.arguments().stream()
                                .map(argument -> new ListedPrompt.Argument(argument.name(),
                                        argument.description(),
                                        Boolean.TRUE.equals(argument.required())))
                                .toList()));
            }
            cursor = StandardConnection.next(cursor, page.nextCursor());
        } while (cursor != null);
        return prompts;
    }

    @Override
    public Text readResource(String uri) {
        TextParts parts = new TextParts();
        client.resource(uri).callTimeout(timeout).read().contents()
                .forEach(contents -> add(parts, contents));
        return parts.joined("\n");
    }

    @Override
    public Text getPrompt(String name, Map<String, String> arguments) {
        List<McpSchema.PromptMessage> messages =
                client.prompt(name).arguments(arguments).callTimeout(timeout).get().messages();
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
        try {
            transport.close();
        } catch (Exception e) {
            // The server has gone, which is what closing wants.
        }
    }
}
