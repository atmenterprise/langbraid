// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** A run knows who it works for, and so does everything it calls. */
@Timeout(10)
class UserAndTenantTest {

    record Item(String id) {}

    private static final RunOptions ANA = RunOptions.defaults().withUser("ana").withTenant("acme");
    private static final RunOptions BEN = RunOptions.defaults().withUser("ben").withTenant("other");

    private final RunStore store = new InMemoryRunStore();
    /** Who each part of a run saw, as "part: user at tenant". */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    @Test
    void toolsInterceptorsAndProvidersSeeThem() {
        Agent<String> agent = Agent.builder("agent")
                .model(ScriptedModel.of(
                        toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Done")))
                .toolProvider(context -> {
                    see("provider", context);
                    return List.of(save());
                })
                .interceptModel((request, context, next) -> {
                    see("model", context);
                    return next.proceed(request);
                })
                .interceptTools((call, context, next) -> {
                    see("tool interceptor", context);
                    return next.proceed(call);
                })
                .store(store).build();

        RunResult<String> result = agent.run("Go", ANA);

        assertInstanceOf(RunResult.Completed.class, result);
        assertEquals(Set.of("provider: ana at acme", "model: ana at acme",
                "tool interceptor: ana at acme", "save: ana at acme"), Set.copyOf(seen));
        JsonNode record = Spec.record(agent, result.run());
        assertEquals("ana", record.at("/run/user").asText());
        assertEquals("acme", record.at("/run/tenant").asText());
    }

    @Test
    void aRunWithoutThemSeesAndExportsNothing() {
        Agent<String> agent = saver("agent");

        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Go"));
        RunResult<String> done = agent.resume(
                waiting.run(), List.of(waiting.pending().getFirst().approve("ben")), BEN);

        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(List.of("save: null at null"), seen, "resuming doesn't add a user");
        JsonNode run = Spec.record(agent, done.run()).path("run");
        assertFalse(run.has("user"));
        assertFalse(run.has("tenant"));
    }

    @Test
    void someoneElseResumesTheRunForItsUser() {
        Agent<String> agent = saver("agent");

        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Go", ANA));
        RunResult<String> done = agent.resume(
                waiting.run(), List.of(waiting.pending().getFirst().approve("ben")), BEN);

        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(List.of("save: ana at acme"), seen);
        JsonNode record = Spec.record(agent, done.run());
        assertEquals("ana", record.at("/run/user").asText());
        assertEquals("ben", record.at("/operations/1/decision/decidedBy").asText());
    }

    @Test
    void agentsAndGraphsThatTheRunCallsInheritThem() {
        // A graph calls an agent, which uses a graph as a tool, which calls an agent that pauses.
        Graph<Item> inner = Graph.builder("inner", Item.class)
                .step("note", ToolEffect.READ_ONLY, (item, context) -> {
                    see("note", context);
                    return item;
                })
                .agent("saver", providedSaver(), Item::id, (item, answer) -> item)
                .start("note").edge("note", "saver").edge("saver", Graph.END)
                .store(store).build();
        Agent<String> middle = Agent.builder("middle")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "inner", "{\"id\":\"7\"}")), text("Done")))
                .tools(inner.asTool("Saves an item")).store(store).build();
        Graph<Item> outer = Graph.builder("outer", Item.class)
                .agent("middle", middle, Item::id, (item, answer) -> item)
                .step("last", ToolEffect.READ_ONLY, (item, context) -> {
                    see("last", context);
                    return item;
                })
                .start("middle").edge("middle", "last").edge("last", Graph.END)
                .store(store).build();

        RunResult<Item> first = outer.run(new Item("7"), ANA);
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, first);
        assertEquals("save", waiting.pending().getFirst().toolName());
        RunResult<Item> done = outer.resume(
                first.run(), List.of(waiting.pending().getFirst().approve("ben")), BEN);

        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(new TreeSet<>(Set.of("note: ana at acme", "provider: ana at acme",
                "save: ana at acme", "last: ana at acme")), new TreeSet<>(seen));
        int runs = 0;
        for (RunId run = done.run(); run != null; run = childOf(outer, run)) {
            JsonNode record = Spec.record(outer, run);
            assertEquals("ana", record.at("/run/user").asText(), record::toString);
            assertEquals("acme", record.at("/run/tenant").asText(), record::toString);
            runs++;
        }
        assertEquals(4, runs);
    }

    @Test
    void theyDoNotChangeTheFingerprint() {
        Agent<String> agent = saver("agent");

        JsonNode without = Spec.record(agent, agent.run("Go").run());
        JsonNode with = Spec.record(agent, agent.run("Go", ANA).run());

        assertEquals(without.at("/run/agent/fingerprint"), with.at("/run/agent/fingerprint"));
    }

    @Test
    void optionsKeepThemAndRefuseBlankOnes() {
        RunId id = RunId.random();
        RunOptions options = ANA.withRunId(id).withEvents(event -> { })
                .withCancellation(new Cancellation()).allowingChangedAgent();

        assertEquals("ana", options.user());
        assertEquals("acme", options.tenant());
        assertEquals(id, options.runId());
        assertNull(options.withUser(null).user());
        assertNull(options.withTenant(null).tenant());
        assertNull(new RunOptions(event -> { }, new Cancellation(), false).user());
        assertNull(new RunOptions(event -> { }, new Cancellation(), false, id).tenant());
        assertThrows(IllegalArgumentException.class, () -> options.withUser(" "));
        assertThrows(IllegalArgumentException.class, () -> options.withTenant(""));
    }

    private static RunId childOf(Graph<?> graph, RunId run) {
        for (JsonNode operation : Spec.record(graph, run).path("operations")) {
            if (operation.has("childRunId")) {
                return new RunId(operation.path("childRunId").asText());
            }
        }
        return null;
    }

    private void see(String part, RunContext context) {
        seen.add(part + ": " + context.user() + " at " + context.tenant());
    }

    private Tool save() {
        return Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    see("save", context);
                    return "saved";
                });
    }

    /** An agent that saves an item once someone approves it. */
    private Agent<String> saver(String name) {
        return Agent.builder(name)
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Done")))
                .tools(save()).requireApproval("save").store(store).build();
    }

    /** As above, but the tool comes from a provider, which also runs to check decisions. */
    private Agent<String> providedSaver() {
        return Agent.builder("saver")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Done")))
                .toolProvider(context -> {
                    see("provider", context);
                    return List.of(save());
                })
                .requireApproval("save").store(store).build();
    }

    @SuppressWarnings("unchecked")
    private static RunResult.AwaitingDecision<String> paused(RunResult<String> result) {
        return assertInstanceOf(RunResult.AwaitingDecision.class, result);
    }
}
