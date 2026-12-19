// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.mcp;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/**
 * Calls one Python, one Go and one Rust MCP tool from a Java agent. The model is scripted, so
 * the run is the same every time and needs no credentials.
 *
 * <p>Run from spikes/v0.2.0-m0 after building the Go and Rust servers (see README.md).
 */
public final class McpToolsSpike {

    private McpToolsSpike() {}

    public static void main(String[] args) throws Exception {
        Path tools = Path.of("mcp-tools").toAbsolutePath();
        Map<String, List<String>> servers = Map.of(
                "python", List.of("uv", "run", "-q", "--script",
                        tools.resolve("python/server.py").toString()),
                "go", List.of(tools.resolve("go/bin/go-tools").toString()),
                "rust", List.of(tools.resolve("rust/target/release/rust-tools").toString()));

        List<McpToolSource> sources = new ArrayList<>();
        try {
            for (String language : List.of("python", "go", "rust")) {
                McpToolSource source = McpToolSource.start(language, servers.get(language));
                sources.add(source);
                System.out.printf("%-6s protocol %s, started in %d ms, lists %s%n", language,
                        source.protocolVersion(), source.startup().toMillis(),
                        source.listed().stream()
                                .map(t -> t.name() + " (hints " + t.annotations() + ")")
                                .toList());
            }

            // The application rates two tools. It leaves sha256 at the default, although the
            // server says it is read-only, to show that a server's hints change nothing.
            Map<String, ToolEffect> allowed = new HashMap<>();
            allowed.put("word_count", ToolEffect.READ_ONLY);
            allowed.put("sha256", null);
            allowed.put("reverse", ToolEffect.READ_ONLY);
            List<Tool> offered = new ArrayList<>();
            sources.forEach(source -> offered.addAll(source.tools(allowed)));
            offered.forEach(tool -> System.out.printf("offered %s as %s%n",
                    tool.spec().name(), tool.spec().effect()));

            ScriptedModel model = ScriptedModel.of(
                    toolCalls(
                            toolCall("1", "word_count", "{\"text\":\"agents that pause and resume\"}"),
                            toolCall("2", "sha256", "{\"text\":\"langbraid\"}"),
                            toolCall("3", "reverse", "{\"text\":\"braid\"}")),
                    text("All three tools answered."));
            Agent<String> agent = Agent.builder("polyglot")
                    .model(model)
                    .instructions("Use every tool once.")
                    .tools(offered.toArray(Tool[]::new))
                    .build();

            long started = System.nanoTime();
            RunResult<String> result = agent.run("Try the tools");
            System.out.printf("%nRun took %d ms%n%n", (System.nanoTime() - started) / 1_000_000);
            System.out.println(RunTimeline.render(agent.runRecord(result.run())));
        } finally {
            sources.forEach(McpToolSource::close);
        }
    }
}
