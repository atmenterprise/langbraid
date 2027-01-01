// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.ModelLimiter;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Limits;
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

    @Test
    void hasTheSmallestContextWindowThatIsKnown() {
        ScriptedModel unknown = ScriptedModel.of();

        assertEquals(1000, FallbackModel.of(unknown, unknown.withContextWindow(2000),
                unknown.withContextWindow(1000).withName("two", "second")).info().contextWindow());
        assertNull(FallbackModel.of(unknown, unknown).info().contextWindow());
        assertThrows(IllegalArgumentException.class, () -> unknown.withContextWindow(0));
    }

    @Test
    void countsTokensForWhicheverModelNeedsMost() throws ModelException {
        ChatRequest request =
                new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 9);
        ChatModel unable = ScriptedModel.of();
        ChatModel broken = counting(() -> {
            throw new ModelException("busy", true, null);
        });
        ChatModel ten = counting(() -> OptionalLong.of(10));
        ChatModel twelve = counting(() -> OptionalLong.of(12));

        assertEquals(OptionalLong.of(12),
                FallbackModel.of(broken, ten, twelve, unable).countTokens(request));
        assertEquals(OptionalLong.empty(), FallbackModel.of(unable, unable).countTokens(request));
        assertThrows(ModelException.class,
                () -> FallbackModel.of(unable, broken).countTokens(request));
    }

    private static ScriptedReply busy(Duration retryAfter) {
        return (request, onDelta) -> {
            throw new ModelException("busy", true, retryAfter, null);
        };
    }

    @Test
    void aRetryWaitsOnlyForTheModelThatIsReadyFirst() {
        ChatRequest request =
                new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 9);
        ScriptedModel first = ScriptedModel.of(busy(Duration.ofSeconds(60)));

        ModelException failed = assertThrows(ModelException.class, () -> FallbackModel.of(
                first, ScriptedModel.of(busy(Duration.ofSeconds(5))))
                .chat(request, delta -> { }));
        Duration wait = failed.retryAfter().orElseThrow();
        assertTrue(wait.compareTo(Duration.ofSeconds(5)) <= 0, wait::toString);
        assertTrue(wait.compareTo(Duration.ofSeconds(1)) > 0, wait::toString);

        failed = assertThrows(ModelException.class, () -> FallbackModel.of(
                ScriptedModel.of(busy(Duration.ofSeconds(60))), ScriptedModel.of(failure(true)))
                .chat(request, delta -> { }));
        assertEquals("scripted failure", failed.getMessage());
        assertTrue(failed.retryAfter().isEmpty(), "the second didn't ask for a wait");
    }

    /** The first model asks for longer than the run may take, but the second can still answer. */
    @Test
    void aLongWaitOfOneModelDoesNotEndARunThatAnotherCanServe() {
        ScriptedModel first = ScriptedModel.of(busy(Duration.ofHours(1)), text("too early"))
                .withName("one", "first");
        ScriptedModel second = ScriptedModel.of(busy(Duration.ofMillis(20)), text("Hello"))
                .withName("two", "second");
        Agent<String> agent = agent(FallbackModel.of(first, second));

        RunResult<String> result = agent.run("Hi");

        assertEquals("Hello", ((RunResult.Completed<String>) result).output());
        assertEquals(1, first.requests().size());
        JsonNode call = Spec.record(agent, result.run()).at("/operations/0");
        assertEquals("two", call.get("provider").asText());
        assertEquals("first", call.at("/fallbacks/1/from/model").asText());
        assertTrue(call.at("/fallbacks/1/reason/value").asText().startsWith("Not called"));
    }

    /** The first model is broken, and the second is ready only after the quick retries. */
    @Test
    void theLastAttemptWaitsForAModelThatWillBeReady() {
        ScriptedModel broken = ScriptedModel.of(failure(true), failure(true), failure(true));
        ScriptedModel second = ScriptedModel.of(busy(Duration.ofMillis(300)), text("Hello"));
        assertEquals("Hello", agent(FallbackModel.of(broken, second)).call("Hi"));
        assertEquals(3, broken.requests().size());

        // There is no time to wait, so the first model is tried again instead.
        ScriptedModel recovers = ScriptedModel.of(failure(true), failure(true), text("Back"));
        assertEquals("Back", agent(FallbackModel.of(
                recovers, ScriptedModel.of(busy(Duration.ofHours(1))))).call("Hi"));
    }

    @Test
    void aModelThatIsPassedOverIsNotCountedAsACall() {
        ScriptedModel first = ScriptedModel.of(busy(Duration.ofHours(1)));
        FallbackModel model = FallbackModel.of(first, ScriptedModel.byTurn(text("Hello")));
        assertEquals("Hello", agent(model).call("Hi"));
        Agent<String> oneCall = Agent.builder("a").model(model)
                .limits(Limits.defaults().withMaxModelCalls(1)).build();
        RunResult<String> result = oneCall.run("Hi");
        assertEquals("Hello", ((RunResult.Completed<String>) result).output());
        Spec.record(oneCall, result.run());
    }

    @Test
    void passesOverALimitedModelWhoseProviderAskedAnotherAgentToWait() {
        ModelLimiter limiter = ModelLimiter.builder().build();
        Agent<String> other = Agent.builder("b").retryPolicy(RetryPolicy.none())
                .model(limiter.limit(ScriptedModel.of(busy(Duration.ofHours(1))))).build();
        assertThrows(AgentException.class, () -> other.run("Hi"));
        ScriptedModel first = ScriptedModel.of(text("too early"));

        assertEquals("Hello", agent(FallbackModel.of(
                limiter.limit(first), ScriptedModel.of(text("Hello")))).call("Hi"));
        assertEquals(List.of(), first.requests());
    }

    private interface Counter {
        OptionalLong count() throws ModelException;
    }

    private static ChatModel counting(Counter counter) {
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return new ModelInfo("test", "counting", Set.of());
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) {
                throw new UnsupportedOperationException();
            }

            @Override
            public OptionalLong countTokens(ChatRequest request) throws ModelException {
                return counter.count();
            }
        };
    }
}
