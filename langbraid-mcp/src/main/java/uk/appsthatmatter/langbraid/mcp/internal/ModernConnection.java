// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.net.http.HttpClient;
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
                // A redirect could take the authorization header to another host.
                .customizeClient(client -> client.followRedirects(HttpClient.Redirect.NEVER));
        Authorization authorization = http.authorization();
        if (authorization.isPresent()) {
            builder.requestCustomizer(McpHttpRequestCustomizer.fromSync(
                    (request, headers, context) ->
                            headers.set(Authorization.HEADER, authorization.value())));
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
        McpSyncClient.ToolSpec call = client.tool(tool).arguments(arguments).callTimeout(timeout);
        McpSchema.CallToolResult result = (meta.isEmpty() ? call : call.meta(meta)).call();
        List<String> parts = new ArrayList<>();
        for (McpSchema.Content content : result.content()) {
            parts.add(content instanceof McpSchema.TextContent text
                    ? text.text()
                    : "[" + content.type() + " content]");
        }
        return new CallResult(String.join("\n", parts), Boolean.TRUE.equals(result.isError()));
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
