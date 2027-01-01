// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.McpSyncListFilter;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * The MCP revisions up to {@code 2025-11-25}, which begin with {@code initialize}, through the
 * SDK's stateless server. It opens no sessions, so there is no session ID to steal, and a request
 * can go to a server that was started after the one before it.
 */
final class StandardProtocol implements McpStatelessServerTransport {

    private static final String CALLER = "caller";

    private final McpStatelessSyncServer server;
    private volatile McpStatelessServerHandler handler;

    StandardProtocol(RunTools tools, McpJsonMapper json, String version) {
        McpServer.StatelessSyncSpecification builder = McpServer.sync(this)
                .jsonMapper(json)
                .serverInfo("langbraid", version)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                // The SDK logs the arguments it refuses. The run handling checks them too.
                .validateToolInputs(false)
                // On the request's own thread, which is virtual, so it may block.
                .immediateExecution(true);
        McpSyncListFilter<McpSchema.Tool> offered =
                (context, tool) -> tools.isOffered(caller(context), tool.name());
        builder.addToolFilter(offered);
        for (ToolDefinition tool : tools.all()) {
            builder.toolCall(tool(tool), (context, call) -> result(tools.call(
                    caller(context), tool.name(), call.arguments(), call.meta())));
        }
        server = builder.build();
    }

    Answer handle(Caller caller, Object id, String method, Object params) {
        McpSchema.JSONRPCResponse response = handler.handleRequest(
                McpTransportContext.create(Map.of(CALLER, caller)),
                new McpSchema.JSONRPCRequest("2.0", method, id, params)).block();
        McpSchema.JSONRPCResponse.JSONRPCError error = response.error();
        if (error != null && error.code() == McpSchema.ErrorCodes.INTERNAL_ERROR) {
            // The SDK puts the exception's text in it.
            return Answer.error(200, id, error.code(), "Internal error");
        }
        return new Answer(200, response);
    }

    private static Caller caller(McpTransportContext context) {
        return (Caller) context.get(CALLER);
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
        // The SDK's builder refuses a result without structured content.
        return new McpSchema.CallToolResult(
                List.of(McpSchema.TextContent.builder(reply.text()).build()),
                reply.isError(), reply.structured(), null);
    }

    @Override
    public void setMcpHandler(McpStatelessServerHandler value) {
        handler = value;
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.empty();
    }

    void stop() {
        server.close();
    }
}
