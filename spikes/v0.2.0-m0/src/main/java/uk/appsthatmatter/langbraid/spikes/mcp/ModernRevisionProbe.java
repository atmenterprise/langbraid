// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Asks each server, through the Java SDK's client for the 2026-07-28 revision, which revisions it
 * supports, and calls its tool. Answers the open decision on the MCP revision.
 */
public final class ModernRevisionProbe {

    private ModernRevisionProbe() {}

    public static void main(String[] args) {
        Path tools = Path.of("mcp-tools").toAbsolutePath();
        Map<String, List<String>> servers = new java.util.LinkedHashMap<>();
        servers.put("python", List.of("uv", "run", "-q", "--script",
                tools.resolve("python/server.py").toString()));
        servers.put("go", List.of(tools.resolve("go/bin/go-tools").toString()));
        servers.put("rust", List.of(tools.resolve("rust/target/release/rust-tools").toString()));
        Map<String, Map<String, Object>> calls = Map.of(
                "python", Map.of("word_count", Map.of("text", "one two three")),
                "go", Map.of("sha256", Map.of("text", "x")),
                "rust", Map.of("reverse", Map.of("text", "abc")));

        for (var server : servers.entrySet()) {
            List<String> command = server.getValue();
            try (StdioMcpClientTransport transport = StdioMcpClientTransport.builder(
                            ServerParameters.builder(command.getFirst())
                                    .args(command.subList(1, command.size())).build())
                    .jsonMapper(new JacksonMcpJsonMapper(new ObjectMapper()))
                    .stderrConsumer(line -> { })
                    .start()) {
                McpSyncClient client = McpClient.sync(transport)
                        .jsonMapper(new JacksonMcpJsonMapper(new ObjectMapper()))
                        .clientInfo(new McpSchema.Implementation("langbraid-spike", null, "0.0.0", null, null, null))
                        .roundTimeout(Duration.ofSeconds(30))
                        .build();
                String versions;
                try {
                    versions = String.valueOf(client.discover().supportedVersions());
                } catch (RuntimeException e) {
                    versions = "discover failed: " + e.getMessage();
                }
                String result;
                try {
                    var call = calls.get(server.getKey()).entrySet().iterator().next();
                    @SuppressWarnings("unchecked")
                    Map<String, Object> arguments = (Map<String, Object>) call.getValue();
                    result = String.valueOf(client.tool(call.getKey()).arguments(arguments).call()
                            .content());
                } catch (RuntimeException e) {
                    result = "call failed: " + e.getMessage();
                }
                System.out.printf("%-6s supported %s%n       call: %s%n", server.getKey(), versions,
                        result.length() > 160 ? result.substring(0, 160) : result);
            } catch (RuntimeException e) {
                System.out.printf("%-6s failed to start: %s%n", server.getKey(), e.getMessage());
            }
        }
        System.exit(0);
    }
}
