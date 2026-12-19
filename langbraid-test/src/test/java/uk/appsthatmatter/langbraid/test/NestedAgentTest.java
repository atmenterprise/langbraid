// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;

@Timeout(10)
class NestedAgentTest {

    private static final ScriptedReply CALL_HELPER =
            toolCalls(toolCall("1", "helper", "{\"input\":\"Find it\"}"));

    @Test
    void sharesTheStoreEventsAndUsageOfItsCaller() {
        ScriptedModel helperModel = ScriptedModel.of(text("Found"));
        ScriptedModel model = ScriptedModel.of(CALL_HELPER, text("Done"));
        Agent<String> agent = agent(model, helper(helperModel, Limits.defaults()));
        Events events = new Events();

        RunResult<String> result = agent.run("Hi", events);

        assertEquals("Find it", helperModel.requests().getFirst().messages().getFirst().text());
        assertEquals("Found", lastResult(model));
        assertEquals(new Usage(30, 15), result.usage());
        assertEquals(
                List.of("started main", "message 1", "tool helper", "started helper",
                        "text Found", "message 1", "finished COMPLETED", "tool helper done",
                        "text Done", "message 3", "finished COMPLETED"),
                events.summary());

        JsonNode call = Spec.record(agent, result.run()).at("/operations/1");
        JsonNode child = Spec.record(agent, new RunId(call.get("childRunId").asText()));
        assertEquals(result.run().value(), child.at("/run/parentRunId").asText());
        assertEquals(call.get("id"), child.at("/run/parentOperationId"));
        assertEquals(call.get("id").asText(), events.all().get(4).parentCallId());
    }

    @Test
    void itsOwnLimitIsReportedToTheCaller() {
        Limits oneCall = Limits.defaults().withMaxModelCalls(1);
        ScriptedModel model = ScriptedModel.of(CALL_HELPER, text("Done"));
        Agent<String> agent =
                agent(model, helper(ScriptedModel.of(failure(true), text("Found")), oneCall));

        assertEquals("Done", agent.call("Hi"));

        assertEquals("helper stopped without an answer: it reached its limit of model_calls",
                lastResult(model));
    }

    @Test
    void theCallersLimitStopsBoth() {
        Agent<String> helper =
                helper(ScriptedModel.of(failure(true), text("Found")), Limits.defaults());
        Agent<String> agent = Agent.builder("main")
                .model(ScriptedModel.of(CALL_HELPER, text("never")))
                .tools(helper.asTool("Help"))
                .limits(Limits.defaults().withMaxModelCalls(2))
                .build();

        RunResult<String> result = agent.run("Hi");

        assertEquals(Limit.MODEL_CALLS,
                assertInstanceOf(RunResult.LimitReached.class, result).limit());
    }

    private static Agent<String> helper(ScriptedModel model, Limits limits) {
        return Agent.builder("helper").model(model).limits(limits)
                .retryPolicy(new RetryPolicy(3, Duration.ZERO)).build();
    }

    private static Agent<String> agent(ScriptedModel model, Agent<?> helper) {
        return Agent.builder("main").model(model).tools(helper.asTool("Help")).build();
    }

    private static String lastResult(ScriptedModel model) {
        Part result = model.requests().getLast().messages().getLast().parts().getFirst();
        return ((Part.ToolResult) result).content();
    }
}
