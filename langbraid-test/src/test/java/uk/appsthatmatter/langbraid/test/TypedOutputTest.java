// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.message;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.InvalidOutputException;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

class TypedOutputTest {

    record City(String name, int people) {}

    record Empty() {}

    private static final String LEEDS = "{\"name\":\"Leeds\",\"people\":800000}";
    private static final City EXPECTED = new City("Leeds", 800_000);

    @Test
    void usesAToolWhenTheModelHasNoStructuredOutput() {
        ScriptedModel model = toolsOnly(toolCalls(toolCall("1", "submit_answer", LEEDS)));

        assertEquals(EXPECTED, agent(model).build().call("Hi"));

        ChatRequest request = model.requests().getFirst();
        assertNull(request.outputSchemaJson());
        assertEquals("submit_answer", request.tools().getFirst().name());
    }

    @Test
    void asksOnceForACorrection() {
        ScriptedModel model = ScriptedModel.of(text("{\"name\":\"Leeds\"}"), text(LEEDS));
        Events events = new Events();

        agent(model).build().run("Hi", events);

        assertEquals("The answer does not match the required format: people is missing."
                        + " Reply again with the corrected answer only.",
                model.requests().get(1).messages().getLast().text());
        assertTrue(events.summary().contains("discarded"));
    }

    @Test
    void remindsTheModelToUseTheOutputTool() {
        ScriptedModel model = toolsOnly(
                text("It is Leeds"), toolCalls(toolCall("1", "submit_answer", LEEDS)));

        assertEquals(EXPECTED, agent(model).build().call("Hi"));

        assertEquals("Submit the final answer by calling submit_answer.",
                model.requests().get(1).messages().getLast().text());
    }

    @Test
    void doesNotAcceptAnAnswerGivenBeforeToolResults() {
        Tool look = Tools.of(
                "look", "Look", Empty.class, ToolEffect.READ_ONLY, (in, ctx) -> "seen");
        ScriptedModel model = toolsOnly(
                toolCalls(
                        toolCall("1", "submit_answer", "{}"), toolCall("2", "look", "{}")),
                toolCalls(toolCall("3", "submit_answer", LEEDS)));

        assertEquals(EXPECTED, agent(model).tools(look).build().call("Hi"));

        List<Part> results = model.requests().get(1).messages().getLast().parts();
        assertEquals(new Part.ToolResult(
                "1", "submit_answer", Prompts.DEFAULTS.outputToolNotAlone(), true), results.get(0));
        assertEquals(new Part.ToolResult("2", "look", "seen", false), results.get(1));
    }

    @Test
    void failsWithTheRawAnswerWhenCorrectionsRunOut() {
        Agent<City> agent = agent(ScriptedModel.of(text("no"), text("still no"))).build();

        InvalidOutputException e =
                assertThrows(InvalidOutputException.class, () -> agent.call("Hi"));

        assertEquals("still no", e.rawOutput());
        assertEquals("failed", Spec.record(agent, e.run()).at("/run/status").asText());
    }

    @Test
    void neverUsesAnIncompleteResponse() {
        Agent<City> agent = agent(ScriptedModel.of(message(
                StopReason.MAX_TOKENS, new Part.Text(LEEDS)))).build();
        assertThrows(AgentException.class, () -> agent.call("Hi"));
    }

    private static ScriptedModel toolsOnly(ScriptedReply... replies) {
        return ScriptedModel.of(replies).withCapabilities(ModelInfo.Capability.TOOLS);
    }

    private static AgentBuilder<City> agent(ScriptedModel model) {
        return Agent.builder("agent").model(model).output(City.class);
    }
}
