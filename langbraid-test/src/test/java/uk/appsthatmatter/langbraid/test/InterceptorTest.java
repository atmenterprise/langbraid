// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.core.tool.Tools;

class InterceptorTest {

    record Amount(int amount) {}

    private final List<String> steps = new CopyOnWriteArrayList<>();

    @Test
    void theFirstModelInterceptorIsOutermost() {
        Agent.builder("agent").model(ScriptedModel.of(text("Hello")))
                .interceptModel(named("outer")).interceptModel(named("inner"))
                .build().call("Hi");
        assertEquals(List.of("outer in", "inner in", "inner out", "outer out"), steps);
    }

    @Test
    void recordsAChangedRequestWithoutChangingTheConversation() {
        ScriptedModel model = ScriptedModel.of(text("Hello"));
        Agent<String> agent = Agent.builder("agent").model(model).instructions("Original")
                .interceptModel((request, context, next) -> next.proceed(new ChatRequest(
                        "Changed", request.messages(), request.tools(),
                        request.outputSchemaJson(), request.maxOutputTokens())))
                .build();

        RunResult<String> result = agent.run("Hi");

        assertEquals("Changed", model.requests().getFirst().instructions());
        JsonNode record = Spec.record(agent, result.run());
        assertEquals("Original", record.at("/conversation/instructions/value").asText());
        assertEquals("Changed", record.at(
                "/operations/0/attempts/0/changedRequest/instructions/value").asText());
    }

    @Test
    void recordsToolsAddedToARequest() {
        ToolSpec search = new ToolSpec("search", "Search", "{}", ToolEffect.READ_ONLY);
        ScriptedModel model = ScriptedModel.of(text("Hello"));
        Agent<String> agent = Agent.builder("agent").model(model)
                .interceptModel((request, context, next) -> next.proceed(new ChatRequest(
                        request.instructions(), request.messages(), request.tools(),
                        request.outputSchemaJson(), request.maxOutputTokens(),
                        List.of(new ToolAddition(1, List.of(search))))))
                .build();

        RunResult<String> result = agent.run("Hi");

        JsonNode added = Spec.record(agent, result.run())
                .at("/operations/0/attempts/0/changedRequest/toolAdditions/0");
        assertEquals(1, added.path("afterMessage").asInt());
        assertEquals("search", added.at("/tools/0/name").asText());
    }

    @Test
    void canAnswerWithoutTheModel() {
        ScriptedModel model = ScriptedModel.of();
        Agent<String> agent = Agent.builder("agent").model(model)
                .interceptModel((request, context, next) -> new ChatResponse(
                        new Message(Message.Role.ASSISTANT, List.of(new Part.Text("Cached"))),
                        StopReason.COMPLETE, Usage.NONE, "cache"))
                .build();

        RunResult<String> result = agent.run("Hi");

        assertEquals("Cached",
                assertInstanceOf(RunResult.Completed.class, result).output());
        assertEquals(0, Spec.record(agent, result.run()).at("/operations/0/attempts").size());
    }

    @Test
    void canChangeToolArgumentsWithinTheSchema() {
        ScriptedModel model = ScriptedModel.of(
                toolCalls(toolCall("1", "pay", "{\"amount\":500}")), text("Done"));
        Agent<String> agent = payments(model, "{\"amount\":100}");

        RunResult<String> result = agent.run("Hi");

        assertEquals(List.of("paid 100"), steps);
        JsonNode record = Spec.record(agent, result.run());
        assertEquals(100, record.at("/operations/1/arguments/value/amount").asInt());
        assertEquals(500, record.at(
                "/conversation/messages/1/parts/0/arguments/value/amount").asInt());
    }

    @Test
    void invalidReplacementArgumentsNeverReachTheTool() {
        ScriptedModel model = ScriptedModel.of(
                toolCalls(toolCall("1", "pay", "{\"amount\":500}")), text("Done"));
        payments(model, "{\"amount\":\"lots\"}").call("Hi");
        assertEquals(List.of(), steps);
    }

    private Agent<String> payments(ScriptedModel model, String replacement) {
        Tool pay = Tools.of("pay", "Pay", Amount.class, ToolEffect.SIDE_EFFECT, (in, ctx) -> {
            steps.add("paid " + in.amount());
            return "ok";
        });
        return Agent.builder("agent").model(model).tools(pay)
                .interceptTools((call, context, next) -> next.proceed(new Part.ToolCall(
                        call.id(), call.name(), replacement, call.providerData())))
                .build();
    }

    private ModelInterceptor named(String name) {
        return (request, context, next) -> {
            steps.add(name + " in");
            ChatResponse response = next.proceed(request);
            steps.add(name + " out");
            return response;
        };
    }
}
