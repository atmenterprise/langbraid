// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunResult;

@Timeout(10)
class FallbackTest {

    private static Agent<String> agent(FallbackModel model) {
        return Agent.builder("a").model(model)
                .retryPolicy(new RetryPolicy(3, Duration.ZERO)).build();
    }

    @Test
    void movesToTheNextModelWhenOneFailsBeforeAnyOutput() {
        ScriptedModel first = ScriptedModel.of(failure(true)).withName("one", "first");
        ScriptedModel second = ScriptedModel.of(text("Hello")).withName("two", "second");
        Agent<String> agent = agent(FallbackModel.of(first, second));
        Events events = new Events();

        RunResult<String> result = agent.run("Hi", events);

        assertEquals("Hello", ((RunResult.Completed<String>) result).output());
        assertEquals(List.of("started a", "text Hello", "message 1", "finished COMPLETED"),
                events.summary());
        JsonNode call = Spec.record(agent, result.run()).at("/operations/0");
        assertEquals("two", call.get("provider").asText());
        assertEquals("second", call.get("model").asText());
        JsonNode fallback = call.at("/fallbacks/0");
        assertEquals("first", fallback.at("/from/model").asText());
        assertEquals("second", fallback.at("/to/model").asText());
        assertEquals("scripted failure", fallback.at("/reason/value").asText());
        assertEquals("failed", call.at("/attempts/0/outcome").asText());
        assertFalse(call.at("/attempts/0").has("model"));
        assertEquals("second", call.at("/attempts/1/model").asText());
        assertEquals("succeeded", call.at("/attempts/1/outcome").asText());

        String timeline = RunTimeline.render(agent.runRecord(result.run()));
        assertTrue(timeline.contains("fell back  from one/first to two/second: scripted failure"),
                timeline);
        RunGraph graph = RunGraph.of(agent.runRecord(result.run()));
        assertEquals(List.of("one/first"), graph.nodes().getFirst().fellBackFrom());
        assertTrue(graph.toMermaid().contains("after one/first failed"));
    }

    @Test
    void neverMixesPartialOutputFromTwoModels() {
        ScriptedModel first = ScriptedModel.of(failure(true, "Hel"), text("Hello"))
                .withName("one", "first");
        ScriptedModel second = ScriptedModel.of().withName("two", "second");
        Agent<String> agent = agent(FallbackModel.of(first, second));
        Events events = new Events();

        RunResult<String> result = agent.run("Hi", events);

        assertEquals("Hello", ((RunResult.Completed<String>) result).output());
        assertEquals(List.of(), second.requests(), "output had started, so no fallback");
        assertEquals(List.of("started a", "text Hel", "discarded", "text Hello", "message 1",
                "finished COMPLETED"), events.summary());
        JsonNode call = Spec.record(agent, result.run()).at("/operations/0");
        assertFalse(call.has("fallbacks"));
        assertEquals("first", call.get("model").asText());
    }

    @Test
    void doesNotMoveForAPermanentFailure() {
        ScriptedModel first = ScriptedModel.of(failure(false)).withName("one", "first");
        ScriptedModel second = ScriptedModel.of(text("Hello")).withName("two", "second");

        assertThrows(AgentException.class,
                () -> agent(FallbackModel.of(first, second)).run("Hi"));
        assertEquals(List.of(), second.requests());
    }

    @Test
    void theRetryPolicyStartsAgainWithTheFirstModel() {
        ScriptedModel first = ScriptedModel.of(failure(true), text("First"))
                .withName("one", "first");
        ScriptedModel second = ScriptedModel.of(failure(true, "Sec")).withName("two", "second");

        RunResult<String> result = agent(FallbackModel.of(first, second)).run("Hi");

        assertEquals("First", ((RunResult.Completed<String>) result).output());
        assertEquals(1, second.requests().size());
    }

    @Test
    void offersOnlyWhatEveryModelCanDo() {
        FallbackModel model = FallbackModel.of(ScriptedModel.of(),
                ScriptedModel.of().withCapabilities(ModelInfo.Capability.TOOLS));

        assertEquals(Set.of(ModelInfo.Capability.TOOLS), model.info().capabilities());
        assertThrows(IllegalArgumentException.class,
                () -> FallbackModel.of(ScriptedModel.of(), model));
    }
}
