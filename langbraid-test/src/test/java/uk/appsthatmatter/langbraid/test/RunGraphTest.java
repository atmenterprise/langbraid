// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

@Timeout(10)
class RunGraphTest {

    record City(String city) {}

    @Test
    void showsWhatLedToEachCall() {
        Tool weather = Tools.of("weather", "Weather", City.class, ToolEffect.READ_ONLY,
                (city, context) -> "Sunny");
        Agent<String> agent = Agent.builder("forecaster")
                .model(ScriptedModel.of(
                        toolCalls(toolCall("1", "weather", "{\"city\":\"Leeds\"}"),
                                toolCall("2", "weather", "{\"city\":\"York\"}")),
                        text("Sunny in both")))
                .tools(weather)
                .build();
        RunResult<String> result = agent.run("Weather?");

        RunGraph graph = RunGraph.of(agent.runRecord(result.run()));

        JsonNode json = Spec.check("run-graph", graph.toJson());
        assertEquals(result.run().value(), json.path("runId").asText());
        assertEquals(List.of("model_call", "tool_call", "tool_call", "model_call"),
                graph.nodes().stream().map(RunGraph.Node::type).toList());
        String first = graph.nodes().get(0).id();
        String last = graph.nodes().get(3).id();
        assertEquals(List.of(
                        new RunGraph.Edge(first, graph.nodes().get(1).id()),
                        new RunGraph.Edge(first, graph.nodes().get(2).id()),
                        new RunGraph.Edge(graph.nodes().get(1).id(), last),
                        new RunGraph.Edge(graph.nodes().get(2).id(), last)),
                graph.edges());
        assertEquals("""
                flowchart TD
                    n1(["scripted<br>succeeded"])
                    n2[["weather<br>succeeded"]]
                    n3[["weather<br>succeeded"]]
                    n4(["scripted<br>succeeded"])
                    n1 --> n2
                    n1 --> n3
                    n2 --> n4
                    n3 --> n4
                    classDef problem stroke:#c62828,stroke-width:2px
                    classDef running stroke-dasharray:4 3
                """, graph.toMermaid());
    }

    @Test
    void marksCallsThatDidNotSucceed() {
        Agent<String> agent = Agent.builder("writer")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "save", "{\"city\":\"Leeds\"}")),
                        text("Not saved")))
                .tools(Tools.of("save", "Save", City.class, ToolEffect.SIDE_EFFECT,
                        (city, context) -> "saved"))
                .requireApproval("save")
                .build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Save Leeds"));
        assertTrue(RunGraph.of(agent.runRecord(waiting.run())).toMermaid()
                .contains("save<br>awaiting decision"));

        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().reject("ann", "no")));

        RunGraph graph = RunGraph.of(agent.runRecord(waiting.run()));
        Spec.check("run-graph", graph.toJson());
        assertEquals("rejected", graph.nodes().get(1).status());
        assertTrue(graph.toMermaid().contains("class n2 problem"));
    }
}
