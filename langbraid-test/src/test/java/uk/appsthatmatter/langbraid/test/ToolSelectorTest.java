// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.ToolSelection;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Agents that offer only some of their tools at first. */
@Timeout(60)
class ToolSelectorTest {

    record Order(String id) {}

    private static final ProviderData SIGNED = new ProviderData("test", "{\"signature\":\"s\"}");
    private static final ModelInfo.Capability[] WITHOUT_ADDITIONS = {
            ModelInfo.Capability.TOOLS, ModelInfo.Capability.STRUCTURED_OUTPUT};

    private final RunStore store = new InMemoryRunStore();
    private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
    private final List<String> done = new CopyOnWriteArrayList<>();
    private final List<ToolSelection> asked = new CopyOnWriteArrayList<>();

    // The model searches

    @Test
    void theModelFindsATool() {
        Agent<String> agent = searching(ScriptedModel.byTurn(
                search("1", "refund an order"), call("2", "refund"), text("Done")));
        RunId run = completed(agent.run("Go"));

        assertEquals(List.of("lookup", "search_tools"), names(requests.getFirst().tools()));
        assertEquals(requests.getFirst().tools(), requests.getLast().tools());
        assertEquals(List.of("refund"), added(requests.get(1)));
        String result = lastResult(requests.get(1)).content();
        assertTrue(result.contains("refund"), result);
        assertFalse(result.contains("Does refund"), "what a server wrote isn't repeated");
        assertEquals(List.of("refund 7"), done);

        JsonNode record = Spec.record(agent, run);
        assertEquals(1, record.at("/run/toolSelections").size());
        JsonNode selection = record.at("/run/toolSelections/0");
        assertEquals("[\"refund\"]", selection.path("tools").toString());
        assertEquals(record.at("/operations/1/id"), selection.path("foundBy"));
        String timeline = RunTimeline.render(agent.runRecord(run));
        assertTrue(timeline.contains("tools refund"), timeline);
    }

    @Test
    void aModelThatDoesNotAcceptAddedToolsGetsThemInANewSegment() {
        Agent<String> agent = searching(model(false,
                search("1", "refund"), call("2", "refund"), search("3", "ship"),
                call("4", "ship"), text("Done")));
        RunId run = completed(agent.run("Go"));
        assertEquals(List.of("refund 7", "ship 7"), done);
        assertEquals(2, count(run, "segment_started"));
        assertEquals(0, count(run, "tools_added"));
        assertEquals(List.of("lookup", "search_tools", "refund", "ship"),
                names(requests.getLast().tools()));
        Spec.record(agent, run);
    }

    @Test
    void aToolThatWasNotOfferedCanNotBeCalled() {
        completed(searching(ScriptedModel.byTurn(
                // In the same response as the search is too early as well.
                calls(toolCall("1", "search_tools", "{\"query\":\"refund\"}"),
                        toolCall("2", "refund", "{\"id\":\"1\"}"),
                        toolCall("3", "ship", "{\"id\":\"2\"}")),
                text("Done"))).run("Go"));
        List<Part> results = requests.getLast().messages().getLast().parts();
        assertFalse(((Part.ToolResult) results.get(0)).error());
        for (Part part : results.subList(1, 3)) {
            Part.ToolResult result = (Part.ToolResult) part;
            assertTrue(result.error());
            assertTrue(result.content().contains("lookup, search_tools"), result.content());
        }
        assertEquals(List.of(), done);
    }

    @Test
    void aSearchThatFindsNothingNewChangesNothing() {
        Agent<String> agent = searching(ScriptedModel.byTurn(search("1", "weather"),
                search("2", "refund"), search("3", "refund"), calls(toolCall(
                        "4", "search_tools", "{}")), text("Done")));
        RunId run = completed(agent.run("Go"));
        assertTrue(lastResult(requests.get(1)).content().contains("other words"));
        assertFalse(lastResult(requests.get(1)).error());
        assertEquals(lastResult(requests.get(2)).content(), lastResult(requests.get(3)).content());
        assertTrue(lastResult(requests.get(4)).error());
        assertEquals(1, count(run, "tools_selected"));
        assertEquals(1, count(run, "tools_added"));
    }

    @Test
    void anInterceptorThatRefusesASearchKeepsTheToolsAway() {
        RunId run = completed(builder(ScriptedModel.byTurn(search("1", "refund"), text("Done")))
                .toolSelector(ToolSelector.search()).interceptTools((call, context, next) -> {
                    next.proceed(call);
                    return ToolOutput.error("Not you");
                }).build().run("Go"));
        assertEquals(0, count(run, "tools_selected"));
        assertEquals(List.of(), added(requests.getLast()));
    }

    @Test
    void skillsAreOnlyNamedUntilTheModelSearches() {
        Skill billing = Skill.of("billing", "Use for\nmoney matters", "Ask first")
                .withTools(tool("credit", ToolEffect.SIDE_EFFECT));
        Agent<String> agent = builder(ScriptedModel.byTurn(search("1", "money"),
                search("2", "credit"), calls(toolCall("3", "load_skill", "{\"name\":\"billing\"}")),
                call("4", "credit"), text("Done")))
                .skills(Skills.of(billing)).toolSelector(ToolSelector.search()).build();
        completed(agent.run("Go"));
        String instructions = requests.getFirst().instructions();
        assertTrue(instructions.contains("billing"), instructions);
        assertFalse(instructions.contains("money"), instructions);
        String found = lastResult(requests.get(1)).content();
        assertTrue(found.contains("- billing: Use for money matters"), found);
        // A skill's tool comes with the skill.
        assertTrue(lastResult(requests.get(2)).content().contains("Nothing matches"));
        assertEquals(List.of("credit 7"), done);
    }

    @Test
    void oneSearchFindsNoMoreThanWasAskedFor() {
        completed(builder(ScriptedModel.byTurn(search("1", "does"), text("Done")))
                .toolSelector(ToolSelector.search(2)).build().run("Go"));
        assertEquals(2, added(requests.getLast()).size());
        assertThrows(IllegalArgumentException.class, () -> ToolSelector.search(0));
    }

    // The application chooses

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theApplicationChoosesBeforeEachCall(boolean additions) {
        Agent<String> agent = selecting(model(additions,
                call("1", "refund"), call("2", "lookup"), text("Done")),
                List.of("refund"), List.of("ship", "refund", "lookup"), List.of()).build();
        RunId run = completed(agent.run("Go",
                RunOptions.defaults().withUser("ann").withTenant("acme")));

        // What is chosen first is there from the start, and needs neither addition nor segment.
        assertEquals(List.of("lookup", "refund"), names(requests.getFirst().tools()));
        assertEquals(additions ? 0 : 1, count(run, "segment_started"));
        assertEquals(additions ? 1 : 0, count(run, "tools_added"));
        assertEquals(List.of("lookup", "refund"), names(asked.get(1).offered()));
        assertEquals(List.of("ship", "track"), names(asked.get(1).available()));
        assertEquals(3, asked.get(1).messages().size());
        assertEquals("ann", asked.getFirst().run().user());
        assertEquals(run, asked.getFirst().run().runId());
        assertEquals(3, asked.size());
        assertEquals(3, count(run, "tools_selected"), "choosing nothing is a choice as well");

        JsonNode record = Spec.record(agent, run);
        assertEquals(2, record.at("/run/toolSelections").size());
        assertFalse(record.at("/run/toolSelections/1").has("foundBy"));
        assertEquals("[\"ship\"]", record.at("/run/toolSelections/1/tools").toString());
        assertEquals(2, record.at("/conversation/tools").size());
        String timeline = RunTimeline.render(agent.runRecord(run));
        assertTrue(timeline.contains("tools refund"), timeline);
    }

    @Test
    void isNotAskedOnceEveryToolIsOffered() {
        RunId run = completed(selecting(ScriptedModel.byTurn(call("1", "refund"), text("Done")),
                List.of("track", "ship", "refund")).build().run("Go"));
        assertEquals(1, asked.size());
        assertEquals(List.of("lookup", "refund", "ship", "track"),
                names(requests.getFirst().tools()), "in the order of the agent's tools");
        assertEquals(1, count(run, "tools_selected"));
    }

    @Test
    void onlyOwnToolsCanBeChosenAndBuiltInOnesAreAlwaysThere() {
        ScriptedModel plain = ScriptedModel.byTurn(calls(toolCall(
                "1", Prompts.DEFAULTS.outputToolName(),
                "{\"id\":\"9\"}"))).withCapabilities(ModelInfo.Capability.TOOLS);
        RunResult<Order> result = selecting(plain, List.of()).contentStore(
                new InMemoryContentStore()).skills(Skills.of(Skill.of("billing", "Money", "Ask")
                        .withTools(tool("credit", ToolEffect.SIDE_EFFECT))))
                .output(Order.class).build().run("Go");
        assertEquals(new Order("9"),
                assertInstanceOf(RunResult.Completed.class, result).output());
        assertEquals(List.of("lookup", "read_result", "load_skill", "submit_answer"),
                names(requests.getFirst().tools()));
        assertEquals(List.of("refund", "ship", "track"), names(asked.getFirst().available()));
    }

    @Test
    void theToolsOfProvidersCanBeChosen() {
        for (boolean searches : List.of(true, false)) {
            ToolSelector selector = searches
                    ? ToolSelector.search() : selection -> List.of("remote");
            completed(Agent.builder("worker").store(store)
                    .toolProvider(run -> List.of(tool("remote", ToolEffect.SIDE_EFFECT),
                            tool("other", ToolEffect.SIDE_EFFECT)))
                    .model(recording(searches
                            ? ScriptedModel.byTurn(search("1", "remote"), call("2", "remote"),
                                    text("Done"))
                            : ScriptedModel.byTurn(call("2", "remote"), text("Done"))))
                    .toolSelector(selector, "other").build().run("Go"));
        }
        assertEquals(List.of("remote 7", "remote 7"), done);
        Agent<String> missing = Agent.builder("worker").model(ScriptedModel.of(text("Done")))
                .toolProvider(run -> List.of(tool("remote", ToolEffect.SIDE_EFFECT)))
                .toolSelector(ToolSelector.search(), "missing").build();
        assertThrows(AgentException.class, () -> missing.run("Go"));
    }

    // Selectors that go wrong

    @Test
    void aSelectorThatFailsAtTheStartLeavesNoRun() {
        ConversationId id = ConversationId.random();
        IOException cause = new IOException("index is down");
        Agent<String> agent = builder(ScriptedModel.of(text("Done"))).toolSelector(selection -> {
            throw cause;
        }).build();
        AgentException e = assertThrows(AgentException.class, () -> agent.run(
                "Go", RunOptions.defaults().withConversation(id)));
        assertTrue(e.getMessage().contains("tool selector failed: index is down"), e.getMessage());
        assertSame(cause, e.getCause());
        assertFalse(store.exists(e.run()));
        assertEquals(Optional.empty(), new Conversations(store).read(id));
        assertEquals(0, requests.size());
    }

    @Test
    void aSelectorThatFailsLaterFailsTheRun() {
        List<List<String>> bad = Arrays.asList(null, List.of("nothing"),
                Arrays.asList("refund", null), List.of("credit"));
        for (List<String> second : bad) {
            AgentException e = assertThrows(AgentException.class, () -> selecting(
                    ScriptedModel.byTurn(call("1", "lookup"), text("Done")), List.of(), second)
                    .skills(Skills.of(Skill.of("billing", "Money", "Ask")
                            .withTools(tool("credit", ToolEffect.SIDE_EFFECT))))
                    .build().run("Go"));
            assertTrue(e.getMessage().contains("tool selector"), e.getMessage());
            List<JournalEntry> journal = store.read(e.run());
            assertEquals("run_finished", journal.getLast().type());
            assertTrue(journal.getLast().dataJson().contains("tool selector"));
            asked.clear();
        }
    }

    @Test
    void cancellingTheRunInterruptsTheSelector() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        Cancellation cancellation = new Cancellation();
        Thread.ofVirtual().start(() -> {
            try {
                waiting.await();
                cancellation.cancel();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        RunResult<String> result = builder(ScriptedModel.of(text("Done")))
                .toolSelector(selection -> {
                    waiting.countDown();
                    Thread.sleep(Duration.ofSeconds(30));
                    return List.of();
                }).build().run("Go", RunOptions.defaults().withCancellation(cancellation));
        assertInstanceOf(RunResult.Cancelled.class, result);
        assertEquals("run_finished", store.read(result.run()).getLast().type());
        assertEquals(0, requests.size());
    }

    @Test
    void anInterruptedSelectorLeavesACancelledRun() {
        RunResult<String> result = builder(ScriptedModel.of(text("Done")))
                .toolSelector(selection -> {
                    throw new InterruptedException();
                }).build().run("Go");
        assertTrue(Thread.interrupted(), "the thread stays marked");
        assertInstanceOf(RunResult.Cancelled.class, result);
        assertEquals("run_finished", store.read(result.run()).getLast().type());
    }

    // Building

    @Test
    void findsMistakesWhenTheAgentIsBuilt() {
        ToolSelector search = ToolSelector.search();
        assertInvalid("missing", builder(ScriptedModel.of()).toolSelector(search, "missing"));
        assertInvalid("credit", builder(ScriptedModel.of()).toolSelector(search, "credit")
                .skills(Skills.of(Skill.of("billing", "Money", "Ask")
                        .withTools(tool("credit", ToolEffect.SIDE_EFFECT)))));
        assertInvalid("search_tools", builder(ScriptedModel.of()).toolSelector(search)
                .tools(tool("search_tools", ToolEffect.READ_ONLY)));
        assertInvalid("search_tools", builder(ScriptedModel.of()).toolSelector(search)
                .toolPolicy("search_tools", ToolPolicy.none().withCache(5, Duration.ofMinutes(1))));
        assertInvalid("nothing", builder(ScriptedModel.of()).toolSelector(search)
                .requireApproval("nothing"));
        Agent<String> provided = builder(ScriptedModel.of()).toolSelector(search)
                .toolProvider(run -> List.of(tool("search_tools", ToolEffect.READ_ONLY))).build();
        AgentException e = assertThrows(AgentException.class, () -> provided.run("Go"));
        assertTrue(e.getMessage().contains("search_tools"), e.getMessage());
        // Without a search the name is free.
        builder(ScriptedModel.of()).tools(tool("search_tools", ToolEffect.READ_ONLY)).build();
    }

    private static void assertInvalid(String name, AgentBuilder<?> builder) {
        String message = assertThrows(IllegalArgumentException.class, builder::build)
                .getMessage();
        assertTrue(message.contains(name), message);
    }

    @Test
    void withNothingToChooseFromASelectorChangesNothing() {
        List<String> journals = new ArrayList<>();
        for (boolean selects : List.of(false, true)) {
            AgentBuilder<String> plain = Agent.builder("worker").store(store)
                    .model(ScriptedModel.of(text("Done")));
            RunId run = (selects ? plain.toolSelector(ToolSelector.search()) : plain)
                    .build().run("Go").run();
            journals.add(String.join("\n", store.read(run).stream()
                    .map(JournalEntry::dataJson).toList()).replace(run.value(), "RUN"));
        }
        assertEquals(journals.getFirst(), journals.getLast());
    }

    // Rules for chosen tools

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aChosenToolKeepsItsApprovalAndPolicy(boolean additions) {
        Agent<String> agent = builder(model(additions, search("1", "refund track"),
                calls(toolCall("2", "track", "{\"id\":\"1\"}")),
                calls(toolCall("3", "track", "{\"id\":\"1\"}")),
                call("4", "refund"), text("Done")))
                .toolPolicy("track", ToolPolicy.none().withCache(5, Duration.ofMinutes(1)))
                .requireApproval("refund").toolSelector(ToolSelector.search()).build();
        RunResult.AwaitingDecision<String> waiting = awaiting(agent.run("Go",
                RunOptions.defaults().withUser("ann").withTenant("acme")));
        assertEquals("refund", waiting.pending().getFirst().toolName());
        assertEquals(List.of("track 1"), done, "the second was answered from the cache");
        completed(agent.resume(waiting.run(), List.of(waiting.pending().getFirst()
                .replaceArguments("bob", "{\"id\":\"8\"}"))));
        assertEquals(List.of("track 1", "refund 8"), done);
    }

    /** Also if it was there from the start, which only its own journal says. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAgentUsedAsAToolResumesWithItsChosenTools(boolean searches) {
        ScriptedReply[] replies = searches
                ? new ScriptedReply[] {search("1", "refund"), call("2", "refund"), text("Good")}
                : new ScriptedReply[] {call("2", "refund"), text("Good")};
        Tool worker = (searches ? builder(ScriptedModel.byTurn(replies))
                        .toolSelector(ToolSelector.search())
                : selecting(ScriptedModel.byTurn(replies), List.of("refund"), List.of()))
                .requireApproval("refund").build().asTool("Refunds");
        Agent<String> caller = Agent.builder("caller").store(store).tools(worker)
                .model(ScriptedModel.byTurn(toolCalls(
                        toolCall("w", "worker", "{\"input\":\"Go\"}")), text("Done"))).build();
        RunResult.AwaitingDecision<String> waiting = awaiting(caller.run("Go"));
        completed(caller.resume(waiting.run(), List.of(waiting.pending().getFirst()
                .replaceArguments("ann", "{\"id\":\"8\"}"))));
        assertEquals(List.of("refund 8"), done);
        ChatRequest before = requests.get(requests.size() - 2);
        assertEquals(before.tools(), requests.getLast().tools());
        assertEquals(before.toolAdditions(), requests.getLast().toolAdditions());
    }

    // Changes

    @Test
    void everyToolIsPartOfTheAgentAlsoIfItWasNeverOffered() {
        ScriptedReply[] replies = {call("1", "lookup"), text("Done")};
        AgentBuilder<String> original = builder(ScriptedModel.byTurn(replies))
                .toolSelector(ToolSelector.search(), "lookup").requireApproval("lookup");
        RunResult.AwaitingDecision<String> waiting = awaiting(original.build().run("Go"));
        List<AgentBuilder<String>> changed = List.of(
                builder(ScriptedModel.byTurn(replies)).tools(tool("new", ToolEffect.READ_ONLY))
                        .toolSelector(ToolSelector.search()),
                builder(ScriptedModel.byTurn(replies)),
                builder(ScriptedModel.byTurn(replies))
                        .toolSelector(ToolSelector.search(), "ship"));
        for (AgentBuilder<String> each : changed) {
            Agent<String> agent = each.requireApproval("lookup").build();
            assertThrows(ChangedAgentException.class, () -> agent.resume(waiting.run(),
                    List.of(waiting.pending().getFirst().approve("ann"))));
        }
        // How it chooses is not part of it.
        Agent<String> other = builder(ScriptedModel.byTurn(replies))
                .toolSelector(ToolSelector.search(1), "lookup").requireApproval("lookup").build();
        completed(other.resume(waiting.run(),
                List.of(waiting.pending().getFirst().approve("ann"))));
    }

    @Test
    void aChangedAgentKeepsTheChosenToolsItStillHasAndChoosesAgain() {
        ScriptedReply[] replies = {call("1", "refund"), call("2", "track"), text("Done")};
        RunResult.AwaitingDecision<String> waiting = awaiting(selecting(
                ScriptedModel.byTurn(replies), List.of("refund", "ship"))
                .requireApproval("refund").build().run("Go"));
        asked.clear();
        Agent<String> changed = Agent.builder("worker").instructions("Changed").store(store)
                .model(recording(ScriptedModel.byTurn(replies)))
                .tools(tool("refund", ToolEffect.SIDE_EFFECT), tool("track", ToolEffect.READ_ONLY),
                        tool("more", ToolEffect.READ_ONLY))
                .toolSelector(answering(List.of("track"), List.of()))
                .requireApproval("refund").build();
        RunId run = completed(changed.resume(waiting.run(),
                List.of(waiting.pending().getFirst().approve("ann")),
                RunOptions.defaults().allowingChangedAgent()));
        assertEquals(List.of("refund", "track"), names(requests.get(1).tools()));
        assertEquals(List.of("track", "more"), names(asked.getFirst().available()));
        assertEquals(List.of("refund 7", "track 7"), done);
        Spec.record(changed, run);
    }

    /** What a person approved must happen, although the tool has to be found first now. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anApprovedCallStillRunsIfTheAgentGotASelector(boolean additions) {
        ScriptedReply[] replies = {call("1", "refund"), text("Done")};
        RunResult.AwaitingDecision<String> waiting = awaiting(builder(model(additions, replies))
                .requireApproval("refund").build().run("Go"));
        Agent<String> changed = builder(model(additions, replies)).requireApproval("refund")
                .toolSelector(ToolSelector.search(), "lookup").build();
        completed(changed.resume(waiting.run(), List.of(waiting.pending().getFirst()
                        .replaceArguments("ann", "{\"id\":\"8\"}")),
                RunOptions.defaults().allowingChangedAgent()));
        assertEquals(List.of("refund 8"), done);
        assertEquals(List.of("lookup", "search_tools", "refund"),
                names(requests.getLast().tools()));
    }

    // Conversations

    /** What one turn was sent of the turns before it, the next must be sent as well. */
    @ParameterizedTest
    @ValueSource(strings = {"refund", "other"})
    void everyTurnSeesEarlierTurnsTheSame(String usedBefore) {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        completed(Agent.builder("before").store(store)
                .tools(tool(usedBefore, ToolEffect.SIDE_EFFECT))
                .model(ScriptedModel.byTurn(call("1", usedBefore), text("Ready")))
                .build().run("First", turn));
        Agent<String> agent = Agent.builder("worker").store(store)
                .tools(tool("refund", ToolEffect.SIDE_EFFECT), tool("ship", ToolEffect.IDEMPOTENT))
                .model(recording(with(ScriptedModel.of().info(), (request, onDelta) ->
                        (request.messages().getLast().text().equals("Second")
                                ? call("2", "ship") : text("Done")).respond(request, onDelta))))
                .toolSelector(selection -> List.of("ship")).build();
        completed(agent.run("Second", turn));
        completed(agent.run("Third", turn));
        List<Message> second = requests.get(0).messages();
        assertEquals(usedBefore.equals("refund") ? 5 : 3, second.size());
        for (ChatRequest later : requests) {
            assertEquals(second, later.messages().subList(0, second.size()));
        }
        assertEquals(requests.get(1).tools(), requests.getLast().tools());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLaterTurnHasTheToolsOfEarlierOnesAndCanChooseMore(boolean additions) {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        Agent<String> agent = selecting(model(additions, call("1", "refund"), text("Ready"),
                call("3", "ship"), call("4", "refund"), text("Done")),
                List.of("refund"), List.of(), List.of("ship"), List.of(), List.of()).build();
        completed(agent.run("First", turn));
        RunId run = completed(agent.run("Second", turn));

        assertEquals(List.of("refund 7", "ship 7", "refund 7"), done);
        assertEquals(List.of("ship", "track"), names(asked.get(2).available()));
        assertEquals(5, asked.get(2).messages().size());
        ChatRequest second = requests.get(2);
        assertEquals(additions ? List.of("ship") : List.of(), added(second));
        assertEquals(additions ? List.of("lookup", "refund") : List.of("lookup", "refund", "ship"),
                names(second.tools()));
        assertEquals(additions ? 0 : 1, count(run, "segment_started"));
        Spec.record(agent, run);
    }

    /** With nothing but chosen tools, the calls of an earlier turn still need their tools. */
    @Test
    void keepsTheStepsOfAnEarlierTurnWhoseToolWasChosen() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        for (String instructions : List.of("One", "Two")) {
            completed(Agent.builder("worker").instructions(instructions).store(store)
                    .model(recording(ScriptedModel.byTurn(
                            call("1", "refund"), text("Ready"), text("Done"))))
                    .tools(tool("refund", ToolEffect.SIDE_EFFECT),
                            tool("ship", ToolEffect.SIDE_EFFECT))
                    .toolSelector(selection -> selection.messages().size() == 1
                            ? List.of("refund") : List.of()).build().run("Go", turn));
        }
        assertEquals(List.of("refund"), names(requests.getLast().tools()));
        assertEquals(5, requests.getLast().messages().size());
    }

    // Resuming

    /**
     * At every point, a run must go on the same from its checkpoint as from everything, and must
     * not ask for a choice that it has.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesTheSameFromACheckpointAsFromTheWholeJournal(boolean additions) {
        ScriptedReply[] replies = new ScriptedReply[12];
        for (int i = 0; i < replies.length; i++) {
            replies[i] = i == 9 ? call("9", "ship") : i == 11 ? text("Done")
                    : call("" + i, i == 5 ? "refund" : "lookup");
        }
        RunId run = completed(compacting(additions, replies).run("Go"));
        List<JournalEntry> journal = store.read(run);
        assertTrue(journal.stream().anyMatch(entry -> entry.type().equals("segment_started")
                && entry.dataJson().contains("\"summary\"")));
        int choices = 0;
        int resumed = 0;
        for (int size = 1; size < journal.size(); size++) {
            String type = journal.get(size - 1).type();
            choices += type.equals("tools_selected") ? 1 : 0;
            // The others are always saved together with what follows them.
            if (!List.of("model_call_finished", "context_assembled", "tool_requested",
                    "tool_finished", "tools_selected").contains(type)) {
                continue;
            }
            resumed++;
            List<List<ChatRequest>> both = new ArrayList<>();
            List<List<String>> written = new ArrayList<>();
            for (boolean whole : List.of(true, false)) {
                Copy copy = new Copy(whole);
                copy.append(run, 0, journal.subList(0, size));
                requests.clear();
                asked.clear();
                completed(compacting(additions, replies, copy).resume(run));
                both.add(List.copyOf(requests));
                written.add(copy.read(run).stream()
                        .map(entry -> entry.type() + entry.dataJson()).toList());
                assertEquals(11, asked.size() + choices - 1, "after " + size);
            }
            assertEquals(both.getFirst(), both.getLast(), "after " + size);
            assertEquals(written.getFirst(), written.getLast(), "after " + size);
        }
        assertTrue(resumed > 30, "resumed " + resumed);
    }

    private Agent<String> compacting(boolean additions, ScriptedReply... replies) {
        return compacting(additions, replies, store);
    }

    /** Chooses by the latest result, so that it doesn't matter how often it was asked before. */
    private Agent<String> compacting(
            boolean additions, ScriptedReply[] replies, RunStore runs) {
        return builder(byLastCall(model(additions, replies), replies)).store(runs)
                .toolSelector(selection -> {
                    asked.add(selection);
                    Part last = selection.messages().getLast().parts().getLast();
                    return !(last instanceof Part.ToolResult result) ? List.of()
                            : result.callId().equals("2") ? List.of("refund")
                            : result.callId().equals("8") ? List.of("ship") : List.of();
                }, "lookup")
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1500))
                .compactor(Compactor.summarising()).build();
    }

    // Helpers

    private Agent<String> searching(ChatModel model) {
        return builder(model).toolSelector(ToolSelector.search(), "lookup").build();
    }

    @SafeVarargs
    private AgentBuilder<String> selecting(ChatModel model, List<String>... answers) {
        return builder(model).toolSelector(answering(answers), "lookup");
    }

    /** Gives these answers, one each time it is asked. */
    @SafeVarargs
    private ToolSelector answering(List<String>... answers) {
        return selection -> {
            asked.add(selection);
            return answers[asked.size() - 1];
        };
    }

    private AgentBuilder<String> builder(ChatModel model) {
        return Agent.builder("worker").model(recording(model)).instructions("Help").store(store)
                .tools(Tools.of("lookup", "Looks up", Order.class, ToolEffect.READ_ONLY,
                        (order, context) -> "Order " + order.id() + ".".repeat(800)))
                .tools(tool("refund", ToolEffect.SIDE_EFFECT),
                        tool("ship", ToolEffect.IDEMPOTENT), tool("track", ToolEffect.READ_ONLY));
    }

    private Tool tool(String name, ToolEffect effect) {
        return Tools.of(name, "Does " + name, Order.class, effect, (order, context) -> {
            done.add(name + " " + order.id());
            return name + " ok";
        });
    }

    private static ScriptedModel model(boolean additions, ScriptedReply... replies) {
        ScriptedModel model = ScriptedModel.byTurn(replies);
        return additions ? model : model.withCapabilities(WITHOUT_ADDITIONS);
    }

    private static ScriptedReply search(String id, String query) {
        return calls(toolCall(id, "search_tools", "{\"query\":\"" + query + "\"}"));
    }

    private static ScriptedReply call(String id, String tool) {
        return calls(toolCall(id, tool, "{\"id\":\"7\"}"));
    }

    private static ScriptedReply calls(Part.ToolCall... calls) {
        List<Part> parts = new ArrayList<>();
        parts.add(new Part.Reasoning("Hm", SIGNED));
        parts.addAll(List.of(calls));
        return ScriptedReply.message(StopReason.TOOL_CALLS, parts.toArray(Part[]::new));
    }

    private ChatModel recording(ChatModel model) {
        return with(model.info(), (request, onDelta) -> {
            requests.add(request);
            return model.chat(request, onDelta);
        });
    }

    /** Finds its reply by the latest call, because a summary changes how many messages there are. */
    private static ChatModel byLastCall(ChatModel model, ScriptedReply... replies) {
        return with(model.info(), (request, onDelta) -> {
            if (request.tools().isEmpty()) {
                return text("A summary").respond(request, onDelta);
            }
            Part last = request.messages().getLast().parts().getLast();
            int next = last instanceof Part.ToolResult result
                    ? Integer.parseInt(result.callId()) + 1 : 0;
            return replies[next].respond(request, onDelta);
        });
    }

    private static ChatModel with(ModelInfo info, ScriptedReply reply) {
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                return reply.respond(request, onDelta);
            }
        };
    }

    private static List<String> names(List<ToolSpec> tools) {
        return tools.stream().map(ToolSpec::name).toList();
    }

    private static List<String> added(ChatRequest request) {
        return request.toolAdditions().stream()
                .flatMap(each -> names(each.tools()).stream()).toList();
    }

    private static Part.ToolResult lastResult(ChatRequest request) {
        Message last = request.messages().getLast();
        return (Part.ToolResult) last.parts().getLast();
    }

    private int count(RunId run, String type) {
        return (int) store.read(run).stream().filter(entry -> entry.type().equals(type)).count();
    }

    private static RunId completed(RunResult<String> result) {
        return assertInstanceOf(RunResult.Completed.class, result).run();
    }

    private static RunResult.AwaitingDecision<String> awaiting(RunResult<String> result) {
        assertInstanceOf(RunResult.AwaitingDecision.class, result);
        return (RunResult.AwaitingDecision<String>) result;
    }

    /** Can hide that a journal has segments, so that a resume has to read all of it. */
    private static final class Copy implements RunStore {

        private final RunStore inner = new InMemoryRunStore();
        private final boolean readsAll;

        Copy(boolean readsAll) {
            this.readsAll = readsAll;
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public List<JournalEntry> readFromLast(RunId run, String type) {
            return readsAll && type.equals("segment_started")
                    ? List.of() : inner.readFromLast(run, type);
        }
    }
}
