// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

class StreamingTest {

    record Empty() {}

    private final Events events = new Events();

    @Test
    void deliversEventsInOrder() {
        Tool look = Tools.of(
                "look", "Look", Empty.class, ToolEffect.READ_ONLY, (in, ctx) -> "seen");
        Agent<String> agent = agent(
                toolCalls(toolCall("1", "look", "{}")), text("All", " good")).tools(look).build();

        agent.run("Hi", events);

        assertEquals(
                List.of("started agent", "message 1", "tool look", "tool look done",
                        "text All", "text  good", "message 3", "finished COMPLETED"),
                events.summary());
        for (int i = 0; i < events.all().size(); i++) {
            assertEquals(i, events.all().get(i).header().sequence());
        }
        RunEvent modelDone = events.all().get(1);
        RunEvent toolStarted = events.all().get(2);
        assertEquals(modelDone.callId(), toolStarted.parentCallId());
    }

    @Test
    void discardsStreamedTextBeforeARetry() {
        Agent<String> agent = agent(failure(true, "Wro"), text("Right")).build();

        agent.run("Hi", events);

        assertEquals(
                List.of("started agent", "text Wro", "discarded", "text Right", "message 1",
                        "finished COMPLETED"),
                events.summary());
    }

    @Test
    void heldTextIsWhatInterceptorsAccepted() {
        ModelInterceptor redact = (request, context, next) -> {
            ChatResponse response = next.proceed(request);
            return new ChatResponse(
                    new Message(Message.Role.ASSISTANT, List.of(new Part.Text("[removed]"))),
                    response.stopReason(), response.usage(), response.model());
        };
        Agent<String> agent = agent(failure(true, "secret"), text("sec", "ret"))
                .interceptModel(redact).holdTextUntilChecked().build();

        agent.run("Hi", events);

        assertEquals(
                List.of("started agent", "text [removed]", "message 1", "finished COMPLETED"),
                events.summary());
    }

    @Test
    void aBrokenConsumerDoesNotStopTheRun() {
        RunResult<String> result = agent(text("Fine")).build().run("Hi", event -> {
            throw new IllegalStateException("broken consumer");
        });
        assertInstanceOf(RunResult.Completed.class, result);
    }

    private static AgentBuilder<String> agent(ScriptedReply... replies) {
        return Agent.builder("agent")
                .model(ScriptedModel.of(replies))
                .retryPolicy(new RetryPolicy(3, Duration.ZERO));
    }
}
