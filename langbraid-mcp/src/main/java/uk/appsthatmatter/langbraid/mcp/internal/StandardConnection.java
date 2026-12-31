// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Speaks the revision that the SDK's standard client negotiates, such as 2025-11-25. */
public final class StandardConnection implements McpConnection {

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
            case Address.Http http -> http(http, json);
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
                        .endpoint(base + path)
                        .jsonMapper(json)
                        // A redirect could take the authorization header to another host.
                        .customizeClient(client ->
                                client.followRedirects(HttpClient.Redirect.NEVER));
        Authorization authorization = http.authorization();
        if (authorization.isPresent()) {
            builder.addHttpRequestCustomizer((request, method, endpoint, body, context) ->
                    request.setHeader(Authorization.HEADER, authorization.value()));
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
        do {
            McpSchema.ListToolsResult page = client.listTools(cursor);
            for (McpSchema.Tool tool : page.tools()) {
                tools.add(new ListedTool(tool.name(), tool.description(), tool.inputSchema()));
            }
            cursor = page.nextCursor();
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

    @Override
    public void close() {
        client.closeGracefully();
    }
}
