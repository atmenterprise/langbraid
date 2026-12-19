// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.mcp.internal.McpConnection;
import uk.appsthatmatter.langbraid.mcp.internal.ModernConnection;
import uk.appsthatmatter.langbraid.mcp.internal.StandardConnection;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * Calls the example tools in {@code examples/mcp-tools}, written in Python, Go and Rust, from a
 * Java agent. A tool that isn't built, or a missing {@code uv}, skips its test unless the
 * environment variable {@code LANGBRAID_MCP_TOOLS} is {@code required}, as it is in CI.
 */
@Timeout(120)
class PolyglotToolsTest {

    private static final Path TOOLS = Path.of("..", "examples", "mcp-tools").toAbsolutePath()
            .normalize();

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
        "python | word_count | {\"text\":\"one two three\"} | 3",
        "go     | sha256     | {\"text\":\"x\"}             | "
                + "2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881",
        "rust   | reverse    | {\"text\":\"abc\"}           | cba",
    })
    void anAgentCallsAToolWrittenIn(
            String language, String tool, String arguments, String expected) {
        List<String> command = command(language);
        try (McpServers mcp = McpServers.builder()
                .stdio(language, command, Map.of())
                .allow(language, tool)
                .timeout(Duration.ofSeconds(60))
                .build()) {
            List<Tool> tools = mcp.tools(language);
            // The servers say these tools only read. Only the application can say so.
            assertEquals(ToolEffect.SIDE_EFFECT, tools.getFirst().spec().effect());
            assertEquals(ModernConnection.REVISION, mcp.protocolVersion(language));

            ScriptedModel model = ScriptedModel.of(
                    toolCalls(toolCall("1", tool, arguments)), text("Done"));
            Agent<String> agent = Agent.builder("polyglot").model(model).tools(tools).build();

            assertEquals("Done", agent.call("Use the tool"));
            Part.ToolResult result = (Part.ToolResult)
                    model.requests().getLast().messages().getLast().parts().getFirst();
            assertTrue(!result.error() && result.content().contains(expected),
                    result.content());
        }
    }

    /** The SDK's standard client, used for servers without the newest revision. */
    @Test
    void theStandardClientWorksToo() {
        McpConnection.Address address =
                new McpConnection.Address.Stdio(command("rust"), Map.of());
        try (McpConnection connection = StandardConnection.connect(address,
                new JacksonMcpJsonMapper(new ObjectMapper()), Duration.ofSeconds(60), "test")) {
            assertEquals("2025-11-25", connection.protocolVersion());
            assertEquals(List.of("reverse"),
                    connection.listTools().stream().map(McpConnection.ListedTool::name).toList());
            assertEquals(new McpConnection.CallResult("cba", false),
                    connection.call("reverse", Map.of("text", "abc"), Map.of()));
        }
    }

    private static List<String> command(String language) {
        List<String> command = switch (language) {
            case "python" -> List.of("uv", "run", "-q", "--script",
                    TOOLS.resolve("python/server.py").toString());
            case "go" -> List.of(TOOLS.resolve("go/bin/go-tools").toString());
            case "rust" -> List.of(TOOLS.resolve("rust/target/release/rust-tools").toString());
            default -> throw new IllegalArgumentException(language);
        };
        boolean available = language.equals("python")
                ? onPath("uv")
                : Files.isExecutable(Path.of(command.getFirst()));
        if (!available) {
            String message = "The " + language + " tool isn't available: see "
                    + "examples/mcp-tools/README.md";
            if ("required".equals(System.getenv("LANGBRAID_MCP_TOOLS"))) {
                throw new AssertionError(message);
            }
            Assumptions.abort(message);
        }
        return command;
    }

    private static boolean onPath(String program) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String directory : path.split(java.io.File.pathSeparator)) {
            if (Files.isExecutable(Path.of(directory, program))) {
                return true;
            }
        }
        return false;
    }
}
