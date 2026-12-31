// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.Price;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Each scripted call uses 10 input and 5 output tokens, which cost 0.000105 at 3 and 15. */
@Timeout(10)
class CostTest {

    record Query(String q) {}

    private static final Prices PRICES = Prices.builder("USD")
            .price("test", "scripted", Price.perMillionTokens("3", "15"))
            .build();
    private static final ScriptedReply LOOK =
            toolCalls(toolCall("1", "look", "{\"q\":\"x\"}"));

    private final Tool look = Tools.of("look", "Look up", Query.class, ToolEffect.READ_ONLY,
            (query, context) -> "found");

    @Test
    void recordsWhatEachCallCostAndThePriceUsed() {
        Agent<String> agent = Agent.builder("a")
                .model(ScriptedModel.of(LOOK, text("Done")))
                .tools(look)
                .prices(PRICES)
                .build();

        RunResult<String> result = agent.run("Hi");

        JsonNode record = Spec.record(agent, result.run());
        JsonNode cost = record.at("/operations/0/cost");
        assertEquals("USD", cost.get("currency").asText());
        assertEquals(new BigDecimal("0.000105"), cost.get("amount").decimalValue());
        assertEquals(3, cost.get("inputPerMillionTokens").asInt());
        assertEquals(15, cost.get("outputPerMillionTokens").asInt());
        assertEquals(new BigDecimal("0.00021"), record.at("/run/cost/amount").decimalValue());
        String timeline = RunTimeline.render(agent.runRecord(result.run()));
        assertTrue(timeline.contains("cost       0.000105 USD at 3 in and 15 out per million"),
                timeline);
        assertTrue(timeline.contains("0.00021 USD"), timeline);
        RunGraph.Node node = RunGraph.of(agent.runRecord(result.run())).nodes().getFirst();
        assertEquals(new BigDecimal("0.000105"), node.cost());
    }

    /** Costs 0.000825 with {@link #CACHE_PRICES}: 100 uncached, 900 read and 20 of output. */
    private static final Usage CACHED = new Usage(1000, 20, 900, 0);
    /** Costs 0.00375. */
    private static final Usage CACHING = new Usage(1000, 0, 0, 1000);
    private static final Prices CACHE_PRICES = Prices.builder("USD")
            .price("test", "scripted", Price.perMillionTokens("3", "15")
                    .withCacheReads("0.25").withCacheWrites("3.75"))
            .build();

    @Test
    void recordsCachedTokensAndTheirPrices() {
        Agent<String> agent = Agent.builder("a")
                .model(ScriptedModel.of(LOOK.withUsage(CACHING), text("Done").withUsage(CACHED)))
                .tools(look)
                .prices(CACHE_PRICES)
                .build();

        RunResult<String> result = agent.run("Hi");

        assertEquals(CACHING.plus(CACHED), result.usage());
        JsonNode record = Spec.record(agent, result.run());
        assertEquals(new BigDecimal("0.00375"),
                record.at("/operations/0/cost/amount").decimalValue());
        assertEquals(1000, record.at("/operations/0/usage/cacheWriteInputTokens").asInt());
        assertFalse(record.at("/operations/0/usage").has("cacheReadInputTokens"));
        JsonNode cost = record.at("/operations/2/cost");
        assertEquals(new BigDecimal("0.000825"), cost.get("amount").decimalValue());
        assertEquals(new BigDecimal("0.25"), cost.get("cacheReadPerMillionTokens").decimalValue());
        assertEquals(new BigDecimal("3.75"), cost.get("cacheWritePerMillionTokens").decimalValue());
        assertEquals(2000, record.at("/run/usage/inputTokens").asInt());
        assertEquals(900, record.at("/run/usage/cacheReadInputTokens").asInt());
        assertEquals(1000, record.at("/run/usage/cacheWriteInputTokens").asInt());
        assertEquals(new BigDecimal("0.004575"), record.at("/run/cost/amount").decimalValue());
        String timeline = RunTimeline.render(agent.runRecord(result.run()));
        assertTrue(timeline.contains("1000 tokens in (900 read from cache), 20 out"), timeline);
        assertTrue(timeline.contains(
                "at 3 in, 0.25 cache read, 3.75 cache write and 15 out per million"), timeline);
    }

    @Test
    void countsCachedTokensOfEarlierSegmentsAndNestedAgents() {
        InMemoryRunStore store = new InMemoryRunStore();
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(LOOK.withUsage(CACHING), text("Found").withUsage(CACHED)))
                .tools(look)
                .requireApproval("look")
                .store(store)
                .build();
        Agent<String> agent = Agent.builder("main")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}")).withUsage(CACHING),
                        text("Done").withUsage(CACHED)))
                .tools(helper.asTool("Helps"))
                .prices(CACHE_PRICES)
                .store(store)
                .build();

        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Hi"));
        assertEquals(CACHING.plus(CACHING), waiting.usage());
        RunResult<String> done = agent.resume(waiting.run(),
                List.of(waiting.pending().getFirst().approve("ana")));

        assertEquals(new Usage(4000, 40, 1800, 2000), done.usage());
        JsonNode record = Spec.record(agent, done.run());
        assertEquals(new BigDecimal("0.00915"), record.at("/run/cost/amount").decimalValue());
        RunId child = new RunId(record.at("/operations/1/childRunId").asText());
        assertEquals(900,
                Spec.record(helper, child).at("/run/usage/cacheReadInputTokens").asInt());
    }

    @Test
    void reservesForInputThatMayBeWrittenToACache() {
        ScriptedModel model = ScriptedModel.of(text("Done"));
        // About 1,000 input tokens: 0.003 as ordinary input, but 0.00375 if they are cached.
        AgentBuilder<String> builder = Agent.builder("a").model(model).maxOutputTokens(1)
                .limits(Limits.defaults().withMaxCost("0.0035"));
        String input = "word".repeat(1000);

        assertEquals(Limit.COST, assertInstanceOf(RunResult.LimitReached.class,
                builder.prices(CACHE_PRICES).build().run(input)).limit());
        assertEquals(List.of(), model.requests());
        assertInstanceOf(RunResult.Completed.class, builder.prices(PRICES).build().run(input));
    }

    @Test
    void stopsBeforeACallThatCouldGoPastTheLimit() {
        ScriptedModel model = ScriptedModel.of(LOOK, text("Done"));
        // The first call reserves about 0.00022: its input, which includes the tool, and 10
        // output tokens. It costs 0.000105, and the second call's reservation would go past
        // the limit.
        Agent<String> agent = Agent.builder("a")
                .model(model)
                .tools(look)
                .maxOutputTokens(10)
                .prices(PRICES)
                .limits(Limits.defaults().withMaxCost("0.0003"))
                .build();

        RunResult<String> result = agent.run("Hi");

        assertEquals(Limit.COST, assertInstanceOf(RunResult.LimitReached.class, result).limit());
        assertEquals(1, model.requests().size());
        JsonNode limit = Spec.record(agent, result.run()).at("/run/limit");
        assertEquals("cost", limit.get("name").asText());
        assertEquals(new BigDecimal("0.0003"),
                limit.get("allowed").decimalValue().stripTrailingZeros());
        assertTrue(limit.get("used").decimalValue().compareTo(new BigDecimal("0.0003")) > 0);
    }

    @Test
    void reservesTheMostOutputTheCallMayProduce() {
        ScriptedModel model = ScriptedModel.of(text("Done"));
        Agent<String> agent = Agent.builder("a")
                .model(model)
                .maxOutputTokens(1000)
                .prices(PRICES)
                .limits(Limits.defaults().withMaxCost("0.01"))
                .build();

        assertEquals(Limit.COST, assertInstanceOf(RunResult.LimitReached.class,
                agent.run("Hi")).limit());
        assertEquals(List.of(), model.requests());
    }

    @Test
    void aCostLimitNeedsAPriceForEveryModel() {
        Limits limits = Limits.defaults().withMaxCost("1");
        AgentBuilder<String> unpriced = Agent.builder("a").model(ScriptedModel.of())
                .limits(limits);
        AgentBuilder<String> fallbackUnpriced = Agent.builder("a")
                .model(FallbackModel.of(ScriptedModel.of(),
                        ScriptedModel.of().withName("other", "backup")))
                .prices(PRICES)
                .limits(limits);

        assertThrows(IllegalArgumentException.class, unpriced::build);
        assertThrows(IllegalArgumentException.class, fallbackUnpriced::build);
        assertThrows(IllegalArgumentException.class,
                () -> Limits.defaults().withMaxCost(BigDecimal.ZERO));
    }

    @Test
    void aNestedAgentSharesTheCallersPricesAndLimit() {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.of(text("Found"))).build();
        Agent<String> agent = Agent.builder("main")
                .model(ScriptedModel.of(toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}")),
                        text("Done")))
                .tools(helper.asTool("Helps"))
                .prices(PRICES)
                .limits(Limits.defaults().withMaxCost("1"))
                .build();

        RunResult<String> result = agent.run("Hi");

        JsonNode record = Spec.record(agent, result.run());
        assertEquals(new BigDecimal("0.000315"), record.at("/run/cost/amount").decimalValue());
        RunId child = new RunId(record.at("/operations/1/childRunId").asText());
        JsonNode helperRecord = Spec.record(agent, child);
        assertEquals(new BigDecimal("0.000105"),
                helperRecord.at("/operations/0/cost/amount").decimalValue());
    }

    @Test
    void countsWhatEarlierSegmentsCost() {
        Agent<String> agent = Agent.builder("a")
                .model(ScriptedModel.byTurn(LOOK, text("Done")))
                .tools(look)
                .requireApproval("look")
                .prices(PRICES)
                .build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Hi"));
        assertEquals(new BigDecimal("0.000105"),
                Spec.record(agent, waiting.run()).at("/run/cost/amount").decimalValue());

        PendingDecision pending = waiting.pending().getFirst();
        RunResult<String> done = agent.resume(waiting.run(), List.of(pending.approve("ana")));

        assertEquals(new BigDecimal("0.00021"),
                Spec.record(agent, done.run()).at("/run/cost/amount").decimalValue());
    }

    @Test
    void anAgentWithoutPricesRecordsNoCost() {
        Agent<String> agent = Agent.builder("a").model(ScriptedModel.of(text("Done"))).build();

        JsonNode record = Spec.record(agent, agent.run("Hi").run());

        assertFalse(record.at("/run").has("cost"));
        assertFalse(record.at("/operations/0").has("cost"));
    }
}
