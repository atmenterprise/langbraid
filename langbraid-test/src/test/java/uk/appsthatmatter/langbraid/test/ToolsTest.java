// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.tool.FatalToolException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolFunction;
import uk.appsthatmatter.langbraid.core.tool.Tools;

@Timeout(10)
class ToolsTest {

    record Name(String name) {}

    private static final ScriptedReply TWO_CALLS = toolCalls(
            toolCall("1", "greet", "{\"name\":\"Ann\"}"),
            toolCall("2", "greet", "{\"name\":\"Bob\"}"));

    @Test
    void runsToolsTogetherAndKeepsTheirOrder() {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        CountDownLatch bobDone = new CountDownLatch(1);
        ScriptedModel model = ScriptedModel.of(TWO_CALLS, text("Done"));
        Agent<String> agent = agent(model, (in, ctx) -> {
            bothRunning.await();
            if (in.name().equals("Ann")) {
                bobDone.await();
            } else {
                bobDone.countDown();
            }
            return "Hello " + in.name();
        }).build();

        agent.call("Hi");

        assertEquals(List.of("Hello Ann", "Hello Bob"), results(model));
    }

    @Test
    void canRunToolsOneAtATime() {
        AtomicInteger running = new AtomicInteger();
        ScriptedModel model = ScriptedModel.of(TWO_CALLS, text("Done"));
        Agent<String> agent = agent(model, (in, ctx) -> {
            int now = running.incrementAndGet();
            Thread.sleep(20);
            running.decrementAndGet();
            return now;
        }).sequentialTools().build();

        agent.call("Hi");

        assertEquals(List.of("1", "1"), results(model));
    }

    @Test
    void tellsTheModelWhatWentWrong() {
        ScriptedModel model = ScriptedModel.of(
                toolCalls(
                        toolCall("1", "missing", "{}"),
                        toolCall("2", "greet", "{\"name\":7}"),
                        toolCall("3", "greet", "{\"name\":"),
                        toolCall("4", "greet", "{\"name\":\"Ann\"}")),
                text("Done"));
        Agent<String> agent = agent(model, (in, ctx) -> {
            throw new IOException("line busy");
        }).build();

        agent.call("Hi");

        List<String> results = results(model);
        assertEquals("There is no tool named missing. Available tools: greet", results.get(0));
        assertEquals("Invalid arguments: name must be of type \"string\"", results.get(1));
        assertTrue(results.get(2).startsWith("Invalid arguments: not valid JSON"));
        assertEquals("greet failed: line busy", results.get(3));
    }

    @Test
    void aFatalErrorFailsTheRunAfterOtherToolsFinish() {
        Agent<String> agent = agent(ScriptedModel.of(TWO_CALLS), (in, ctx) -> {
            if (in.name().equals("Ann")) {
                throw new FatalToolException("no permission", null);
            }
            Thread.sleep(50);
            return "Hello";
        }).build();

        AgentException e = assertThrows(AgentException.class, () -> agent.call("Hi"));

        JsonNode record = Spec.record(agent, e.run());
        assertEquals("failed", record.at("/run/status").asText());
        assertEquals("failed", record.at("/operations/1/status").asText());
        assertEquals("succeeded", record.at("/operations/2/status").asText());
    }

    @Test
    void asksAProviderOncePerRun() {
        AtomicInteger asked = new AtomicInteger();
        Tool greet = tool((in, ctx) -> "Hello");
        ScriptedModel model = ScriptedModel.of(TWO_CALLS, TWO_CALLS, text("Done"));

        Agent.builder("agent").model(model).toolProvider(run -> {
            asked.incrementAndGet();
            return List.of(greet);
        }).build().call("Hi");

        assertEquals(1, asked.get());
    }

    @Test
    void rejectsUnusableToolsWhenTheAgentIsBuilt() {
        Tool greet = tool((in, ctx) -> "Hello");
        AgentBuilder<String> twice =
                Agent.builder("agent").model(ScriptedModel.of()).tools(greet, greet);
        assertThrows(IllegalArgumentException.class, twice::build);

        AgentBuilder<String> unsupported = Agent.builder("agent")
                .model(ScriptedModel.of().withCapabilities()).tools(greet);
        assertThrows(IllegalStateException.class, unsupported::build);
    }

    private static AgentBuilder<String> agent(ScriptedModel model, ToolFunction<Name> body) {
        return Agent.builder("agent").model(model).tools(tool(body));
    }

    private static Tool tool(ToolFunction<Name> body) {
        return Tools.of("greet", "Greet", Name.class, ToolEffect.READ_ONLY, body);
    }

    /** The tool results in the last request. */
    private static List<String> results(ScriptedModel model) {
        return model.requests().getLast().messages().getLast().parts().stream()
                .map(part -> ((Part.ToolResult) part).content())
                .toList();
    }
}
