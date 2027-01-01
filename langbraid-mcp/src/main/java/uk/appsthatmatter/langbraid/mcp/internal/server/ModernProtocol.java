// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpHeaders;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.McpHeaderDecoder;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import java.util.List;
import java.util.Map;

/**
 * MCP {@code 2026-07-28}, in which every request stands on its own and says which revision it
 * speaks. Its headers repeat parts of its body, for proxies, and must agree with it.
 */
final class ModernProtocol {

    private static final String CALLER = "caller";

    private final McpServer server;

    ModernProtocol(RunTools tools, McpJsonMapper json, String version) {
        server = McpServer.builder()
                .serverInfo(new McpSchema.Implementation(
                        "langbraid", null, version, null, null, null))
                .jsonMapper(json)
                .feature(ToolsFeature.ofSync(repository(tools), json,
                        McpJsonDefaults.getSchemaValidator(), 0, McpSchema.CacheScope.PRIVATE))
                .build();
    }

    /** Whether the request says that it speaks a revision of this kind. */
    static boolean isSpokenIn(Object params) {
        return version(params) != null;
    }

    Answer handle(Caller caller, HeaderAccessor headers, Object id, String method,
            Object params) {
        String mismatch = mismatch(headers, method, params);
        if (mismatch != null) {
            return Answer.error(400, id, McpSchema.ErrorCodes.HEADER_MISMATCH, mismatch);
        }
        McpTransportContext context = McpTransportContext.create(Map.of(CALLER, caller,
                McpHeaders.TRANSPORT_CONTEXT_KEY, McpHeaderDecoder.headers(headers)));
        McpTransportResponse response = server.handleBlocking(
                context, new JsonRpc.JSONRPCRequest(method, id, params)).block();
        return switch (response) {
            case McpTransportResponse.Result result -> new Answer(200, result.response());
            case McpTransportResponse.Error error ->
                    new Answer(status(error.response().error().code()), error.response());
            // No tool here streams.
            default -> throw new IllegalStateException("Unexpected " + response);
        };
    }

    private static McpSyncToolRepository repository(RunTools tools) {
        return new McpSyncToolRepository() {
            @Override
            public ToolsPage list(McpRequestContext context, String cursor) {
                return ToolsPage.of(tools.list(caller(context)).stream()
                        .map(ModernProtocol::tool).toList());
            }

            @Override
            public McpSyncTool find(McpRequestContext context, String name) {
                return tools.list(caller(context)).stream()
                        .filter(tool -> tool.name().equals(name))
                        .findFirst()
                        .map(tool -> McpSyncTool.of(tool(tool), (request, call) ->
                                McpSyncResponse.result(result(tools.call(caller(request), name,
                                        call.arguments(), request.meta())))))
                        .orElse(null);
            }
        };
    }

    private static Caller caller(McpRequestContext context) {
        return (Caller) context.transportContext().get(CALLER);
    }

    private static McpSchema.Tool tool(ToolDefinition tool) {
        return McpSchema.Tool.builder(tool.name(), tool.inputSchema())
                .description(tool.description())
                .outputSchema(tool.outputSchema())
                .annotations(McpSchema.ToolAnnotations.builder()
                        .readOnlyHint(false)
                        .destructiveHint(true)
                        .idempotentHint(tool.idempotent())
                        .openWorldHint(tool.openWorld())
                        .build())
                .build();
    }

    private static McpSchema.CallToolResult result(Reply reply) {
        return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(reply.text()).build())
                .structuredContent(reply.structured())
                .isError(reply.isError())
                .build();
    }

    private static int status(int code) {
        return switch (code) {
            case McpSchema.ErrorCodes.METHOD_NOT_FOUND -> 404;
            case McpSchema.ErrorCodes.INTERNAL_ERROR -> 200;
            default -> 400;
        };
    }

    /** What is wrong with the headers, or null. A repeated header has no single value. */
    private static String mismatch(HeaderAccessor headers, String method, Object params) {
        if (!method.equals(only(headers, McpHttp.Headers.MCP_METHOD))) {
            return "Mcp-Method must be given once, and match the request's method";
        }
        if (!version(params).equals(only(headers, McpHttp.Headers.MCP_PROTOCOL_VERSION))) {
            return "MCP-Protocol-Version must be given once, and match the request's _meta";
        }
        if (method.equals(McpSchema.METHOD_TOOLS_CALL)
                && ((Map<?, ?>) params).get("name") instanceof String name) {
            String given = only(headers, McpHttp.Headers.MCP_NAME);
            if (given == null || !name.equals(McpHeaderDecoder.decodeValue(given))) {
                return "Mcp-Name must be given once, and match the tool's name";
            }
        }
        return null;
    }

    private static String only(HeaderAccessor headers, String name) {
        List<String> values = headers.getHeader(name);
        return values.size() == 1 ? values.getFirst() : null;
    }

    private static String version(Object params) {
        return params instanceof Map<?, ?> map && map.get("_meta") instanceof Map<?, ?> meta
                && meta.get(McpSchema.MetaKeys.PROTOCOL_VERSION) instanceof String version
                && !version.isBlank() ? version : null;
    }
}
