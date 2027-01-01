// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.conversation.Conversation;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationTurn;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Each run continues from the last completed one of its conversation. */
@Timeout(10)
class ConversationTest {

    record Item(String id) {}

    private static final ProviderData SIGNED = new ProviderData("test", "{\"signature\":\"s\"}");
    private static final ScriptedReply THOUGHT = ScriptedReply.message(StopReason.COMPLETE,
            new Part.Reasoning("Hmm", SIGNED), new Part.Opaque(SIGNED),
            new Part.Text("One", SIGNED));
    private static final Message FULL = new Message(Message.Role.ASSISTANT, List.of(
            new Part.Reasoning("Hmm", SIGNED), new Part.Opaque(SIGNED),
            new Part.Text("One", SIGNED)));
    private static final Message PLAIN = assistant("One");

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final ConversationId id = ConversationId.random();
    private final RunOptions turn = RunOptions.defaults().withConversation(id);

    @Test
    void aTurnContinuesFromTheOnesBefore() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"), text("Three"));
        Agent<String> agent = agent(model).limits(Limits.defaults().withMaxModelCalls(1)).build();

        RunId first = agent.run("a", turn).run();
        RunId second = agent.run("b", turn).run();
        RunResult<String> third = agent.run("c", turn);

        assertInstanceOf(RunResult.Completed.class, third, "limits are per run");
        assertEquals(ScriptedReply.DEFAULT_USAGE, third.usage());
        assertEquals(List.of(Message.user("a"), assistant("One"), Message.user("b"),
                assistant("Two"), Message.user("c")), model.requests().getLast().messages());

        JsonNode one = Spec.record(agent, first);
        assertEquals(id.value(), one.at("/run/conversationId").asText());
        assertFalse(one.path("run").has("previousRunId"));
        assertFalse(one.at("/operations/0/request").has("earlierMessageCount"));
        JsonNode three = Spec.record(agent, third.run());
        assertEquals(second.value(), three.at("/run/previousRunId").asText());
        assertEquals(1, three.at("/operations/0/request/messageCount").asInt());
        assertEquals(4, three.at("/operations/0/request/earlierMessageCount").asInt());
        assertEquals(2, three.at("/conversation/messages").size(), "only the run's own");
    }

    @Test
    void readsAConversation() {
        Agent<String> agent = agent(ScriptedModel.of(text("One"), text("Two"))).build();
        RunOptions ana = turn.withUser("ana").withTenant("acme");
        assertTrue(new Conversations(store).read(id).isEmpty());

        RunId first = agent.run("a", ana).run();
        RunId second = agent.run("b", ana).run();

        Conversation read = new Conversations(store).read(id).orElseThrow();
        assertEquals(id, read.id());
        assertEquals(List.of(first, second),
                read.turns().stream().map(ConversationTurn::run).toList());
        assertTrue(read.turns().stream().allMatch(ConversationTurn::started));
        assertEquals("agent", read.turns().getFirst().agentName());
        assertTrue(read.belongsTo("ana", "acme"));
        assertFalse(read.belongsTo("ana", null));
        assertFalse(read.belongsTo("ben", "acme"));
    }

    @Test
    void refusesAnotherUserOrTenant() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Agent<String> agent = agent(model).build();
        agent.run("a", turn.withUser("ana").withTenant("acme"));

        for (RunOptions other : List.of(turn, turn.withUser("ana"), turn.withTenant("acme"),
                turn.withUser("ben").withTenant("acme"),
                turn.withUser("ana").withTenant("other"))) {
            ConversationAccessException refused = assertThrows(
                    ConversationAccessException.class, () -> agent.run("b", other));
            assertFalse(refused.getMessage().contains("ana"), refused.getMessage());
            assertFalse(refused.getMessage().contains("acme"), refused.getMessage());
        }
        assertEquals(1, model.requests().size());
        assertEquals(1, turns().size());
        agent.run("b", turn.withUser("ana").withTenant("acme"));
    }

    @Test
    void refusesAUserInAConversationWithoutOne() {
        Agent<String> agent = agent(ScriptedModel.of(text("One"))).build();
        agent.run("a", turn);
        assertThrows(ConversationAccessException.class,
                () -> agent.run("b", turn.withUser("ana")));
    }

    @Test
    void skipsTurnsThatDidNotComplete() {
        ScriptedModel model = ScriptedModel.of(
                text("One"),
                ScriptedReply.message(StopReason.REFUSED),
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")),
                text("Two"));
        Agent<String> agent = agent(model).tools(save()).build();
        Agent<String> limited = agent(model).tools(save())
                .limits(Limits.defaults().withMaxModelCalls(1)).build();
        Cancellation cancelled = new Cancellation();
        cancelled.cancel();

        RunId first = agent.run("a", turn).run();
        assertThrows(AgentException.class, () -> agent.run("fails", turn));
        assertInstanceOf(RunResult.LimitReached.class, limited.run("stops", turn));
        assertInstanceOf(RunResult.Cancelled.class,
                agent.run("cancelled", turn.withCancellation(cancelled)));
        RunId last = agent.run("b", turn).run();

        assertEquals(List.of(Message.user("a"), assistant("One"), Message.user("b")),
                model.requests().getLast().messages());
        assertEquals(first.value(), Spec.record(agent, last).at("/run/previousRunId").asText());
        assertEquals(5, turns().size());
    }

    @Test
    void refusesATurnWhileTheLastOneIsPaused() {
        ScriptedModel model = ScriptedModel.byTurn(text("One"),
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Two"), text("Three"));
        Agent<String> agent = agent(model).tools(save()).requireApproval("save").build();
        agent.run("a", turn);
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("b", turn));

        ConversationBusyException busy =
                assertThrows(ConversationBusyException.class, () -> agent.run("c", turn));
        assertEquals(waiting.run(), busy.run());
        assertEquals(id, busy.conversation());
        assertTrue(busy.isPaused());
        assertTrue(busy.getMessage().contains(waiting.run().value()), busy.getMessage());

        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ben")));
        List<Message> resumed = model.requests().getLast().messages();
        assertEquals(List.of(Message.user("a"), assistant("One"), Message.user("b")),
                resumed.subList(0, 3));
        assertEquals(5, resumed.size());
        agent.run("c", turn);
        assertEquals(resumed, model.requests().getLast().messages().subList(0, 5));
    }

    @Test
    void aTurnWhoseProcessDiedCanBeGivenUp() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Agent<String> dying = agent(model).store(dyingAt("model_attempt_started")).build();
        Agent<String> agent = agent(model).build();
        assertThrows(Died.class, () -> dying.run("a", turn));

        ConversationBusyException busy =
                assertThrows(ConversationBusyException.class, () -> agent.run("b", turn));
        assertFalse(busy.isPaused());

        Cancellation cancelled = new Cancellation();
        cancelled.cancel();
        assertInstanceOf(RunResult.Cancelled.class, agent.resume(busy.run(), List.of(),
                RunOptions.defaults().withCancellation(cancelled)));
        assertInstanceOf(RunResult.Completed.class, agent.run("b", turn));
        assertEquals(List.of(Message.user("b")), model.requests().getLast().messages());
    }

    @Test
    void aPausedTurnCanBeGivenUp() {
        ScriptedModel model = ScriptedModel.of(
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Two"));
        Agent<String> agent = agent(model).tools(save()).requireApproval("save").build();
        // A changed agent can give it up too, without being allowed to continue it.
        Agent<String> changed = agent(model).instructions("Be brief").toolProvider(context -> {
            throw new IllegalStateException("the tool server is down");
        }).build();
        RunId paused = agent.run("a", turn).run();

        assertInstanceOf(RunResult.Cancelled.class, changed.resume(paused, List.of(), cancelled()));

        JsonNode record = Spec.record(agent, paused);
        assertEquals("cancelled", record.at("/run/status").asText());
        assertEquals("cancelled", record.at("/operations/1/status").asText());
        agent.run("b", turn);
        assertEquals(List.of(Message.user("b")), model.requests().getLast().messages());
    }

    /** Resuming it would otherwise ask whether the tool took effect. */
    @Test
    void aTurnThatDiedInAToolCanBeGivenUp() {
        Agent<String> dying = agent(ScriptedModel.of(
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")))).tools(save())
                .store(dyingAt("tool_finished")).build();
        assertThrows(Died.class, () -> dying.run("a", turn));
        Agent<String> agent = agent(ScriptedModel.of(text("One"))).tools(save()).build();
        RunId run = turns().getLast().run();

        assertInstanceOf(RunResult.Cancelled.class, agent.resume(run, List.of(), cancelled()));
        assertInstanceOf(RunResult.Completed.class, agent.run("b", turn));
    }

    /** Nothing could resume the nested runs afterwards. */
    @Test
    void givingUpATurnEndsTheRunsItStarted() {
        Agent<String> inner = Agent.builder("inner").model(ScriptedModel.of(
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")))).tools(save())
                .requireApproval("save").build();
        Graph<Item> middle = Graph.builder("middle", Item.class)
                .agent("inner", inner, Item::id, (item, answer) -> item)
                .start("inner").edge("inner", Graph.END).build();
        Agent<String> outer = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "middle", "{\"id\":\"7\"}")), text("Two")))
                .tools(middle.asTool("Helps")).build();
        RunId run = outer.run("a", turn).run();

        RunResult<String> ended = outer.resume(run, List.of(), cancelled());

        assertInstanceOf(RunResult.Cancelled.class, ended);
        assertEquals(new Usage(20, 10), ended.usage());
        JsonNode record = Spec.record(outer, run);
        for (int nested = 0; nested < 2; nested++) {
            RunId child = null;
            for (JsonNode operation : record.path("operations")) {
                child = operation.has("childRunId")
                        ? new RunId(operation.path("childRunId").asText()) : child;
            }
            record = Spec.record(outer, child);
            assertEquals("cancelled", record.at("/run/status").asText());
        }
        assertEquals("inner", record.at("/run/agent/name").asText());
        assertInstanceOf(RunResult.Cancelled.class, outer.resume(run));
    }

    /** Outside a conversation nothing has to be freed, so this works as it did before. */
    @Test
    void aPausedRunWithoutAConversationStaysPaused() {
        Agent<String> agent = agent(ScriptedModel.of(
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")))).tools(save())
                .requireApproval("save").build();
        RunId paused = agent.run("a").run();
        assertInstanceOf(RunResult.AwaitingDecision.class,
                agent.resume(paused, List.of(), cancelled()));
    }

    @Test
    void aTurnThatNeverStartedDoesNotBlockTheNext() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Agent<String> agent = agent(model).build();
        RunId lost = RunId.random();
        agent.run("a", turn);
        assertThrows(Died.class, () -> agent(model).store(dyingAt("run_started")).build()
                .run("lost", turn.withRunId(lost)));
        assertEquals(List.of(true, false),
                turns().stream().map(ConversationTurn::started).toList());

        agent.run("b", turn);

        assertEquals(List.of(Message.user("a"), assistant("One"), Message.user("b")),
                model.requests().getLast().messages());
        assertEquals(List.of(true, false, true),
                turns().stream().map(ConversationTurn::started).toList());
        assertThrows(IllegalArgumentException.class, () -> agent.resume(lost));
        assertThrows(IllegalArgumentException.class, () -> agent.runRecord(lost));
    }

    @Test
    void aTurnThatNeverStartedCanBeTriedAgainWithItsId() {
        Agent<String> agent = agent(ScriptedModel.of(text("One"))).build();
        RunOptions chosen = turn.withRunId(RunId.random());
        assertThrows(Died.class, () -> agent(ScriptedModel.of())
                .store(dyingAt("run_started")).build().run("a", chosen));

        assertInstanceOf(RunResult.Completed.class, agent.run("a", chosen));
        assertEquals(1, turns().size());
        assertTrue(turns().getFirst().started());
        assertThrows(ConflictException.class, () -> agent.run("a", chosen));
        assertEquals(1, turns().size());
    }

    /** The first turn is slow, not dead, when the second takes its place. */
    @Test
    void aSlowTurnLosesToTheOneThatOvertookIt() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Agent<String> agent = agent(model).build();
        Agent<String> slow = agent(model)
                .store(before("run_started", () -> agent.run("fast", turn))).build();

        assertThrows(ConflictException.class, () -> slow.run("slow", turn));

        assertEquals(1, model.requests().size());
        agent.run("next", turn);
        assertEquals(List.of(Message.user("fast"), assistant("One"), Message.user("next")),
                model.requests().getLast().messages());
    }

    @Test
    void neverContinuesFromAnotherRunWithTheSameId() {
        ScriptedModel model = ScriptedModel.of(text("Secret"), text("One"), text("Two"));
        Agent<String> agent = agent(model).build();
        RunId taken = RunId.random();
        // Someone else's run takes the ID after the turn was logged.
        Agent<String> unlucky = agent(model).store(before("run_started",
                () -> agent.run("private", RunOptions.defaults().withRunId(taken)))).build();
        assertThrows(ConflictException.class, () -> unlucky.run("a", turn.withRunId(taken)));

        agent.run("b", turn);
        assertEquals(List.of(Message.user("b")), model.requests().getLast().messages());

        assertThrows(ConflictException.class, () -> agent.run("c", turn.withRunId(taken)));
        assertEquals(2, turns().size(), "an ID in use is refused before it is logged");
    }

    @Test
    void failsClearlyIfAnEarlierRunIsGone() {
        Agent<String> agent = agent(ScriptedModel.byTurn(text("1"), text("2"), text("3"))).build();
        RunId first = agent.run("a", turn).run();
        RunId second = agent.run("b", turn).run();

        List<JournalEntry> journal = store.read(second);
        store.delete(second);
        assertEquals(second, assertThrows(
                MissingTurnException.class, () -> agent.run("c", turn)).run(), "the latest");
        store.append(second, 0, journal);
        store.delete(first);
        assertEquals(first, assertThrows(
                MissingTurnException.class, () -> agent.run("c", turn)).run(), "an earlier one");
        assertEquals(2, turns().size());
    }

    @Test
    void keepsReasoningOnlyWhileNothingChanged() {
        ScriptedModel model = ScriptedModel.of(THOUGHT, text("2"), text("3"), text("4"),
                text("5"), text("6"));
        Agent<String> same = agent(model).build();
        same.run("a", turn);
        same.run("b", turn);
        assertEquals(FULL, model.requests().getLast().messages().get(1));
        agent(model).instructions("Be brief").build().run("c", turn);
        assertEquals(PLAIN, model.requests().getLast().messages().get(1), "instructions");
        agent(model).tools(save()).build().run("d", turn);
        assertEquals(PLAIN, model.requests().getLast().messages().get(1), "tools");
        same.run("e", turn);
        assertEquals(FULL, model.requests().getLast().messages().get(1), "changed back");

        ScriptedModel other = ScriptedModel.of(text("7")).withName("test", "newer");
        agent(other).build().run("f", turn);
        assertEquals(PLAIN, other.requests().getLast().messages().get(1), "model");
    }

    @Test
    void leavesOutReasoningOfAFallbackModel() {
        ScriptedModel main = ScriptedModel.of(ScriptedReply.failure(true), text("Two"));
        ChatModel both = FallbackModel.of(main, ScriptedModel.of(THOUGHT).withName("test", "b"));
        Agent<String> agent = agent(both).build();
        agent.run("a", turn);
        agent.run("b", turn);
        assertEquals(PLAIN, main.requests().getLast().messages().get(1));
    }

    /** The fallback's reasoning followed messages that were prepared for the first model. */
    @Test
    void leavesOutReasoningOfAFallbackThatBecameTheMainModel() {
        ScriptedModel backup = ScriptedModel.of(THOUGHT, text("Two")).withName("test", "b");
        agent(FallbackModel.of(ScriptedModel.of(ScriptedReply.failure(true)), backup)).build()
                .run("a", turn);
        agent(backup).build().run("b", turn);
        assertEquals(PLAIN, backup.requests().getLast().messages().get(1));
    }

    @Test
    void leavesOutReasoningWrittenForAChangedRequest() {
        ScriptedModel model = ScriptedModel.of(THOUGHT, text("Two"));
        Agent<String> agent = agent(model).interceptModel((request, context, next) -> {
            List<Message> messages = new ArrayList<>(request.messages());
            messages.add(Message.user("Reminder"));
            return next.proceed(new ChatRequest(request.instructions(), messages,
                    request.tools(), request.outputSchemaJson(), request.maxOutputTokens()));
        }).build();
        agent.run("a", turn);
        agent.run("b", turn);
        assertEquals(PLAIN, model.requests().getLast().messages().get(1));
    }

    /** The turn's own reasoning must go on following the same messages. */
    @Test
    void aTurnResumedWithAnotherModelIsSentTheSameEarlierMessages() {
        ScriptedReply save = toolCalls(toolCall("1", "save", "{\"id\":\"7\"}"));
        ScriptedModel model = ScriptedModel.byTurn(THOUGHT, save);
        ScriptedModel newer = ScriptedModel.byTurn(THOUGHT, save, text("Two"), text("Three"))
                .withName("test", "newer");
        Agent<String> before = agent(model).tools(save()).requireApproval("save").build();
        Agent<String> after = agent(newer).tools(save()).requireApproval("save").build();
        before.run("a", turn);
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, before.run("b", turn));
        List<Message> first = model.requests().getLast().messages();

        after.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ben")));
        assertEquals(first, newer.requests().getLast().messages().subList(0, first.size()));

        after.run("c", turn);
        assertEquals(PLAIN, newer.requests().getLast().messages().get(1));
    }

    @Test
    void anAgentWithoutToolsIsSentNoToolCalls() {
        Agent<Item> typed = Agent.builder("typed").model(ScriptedModel.of(
                ScriptedReply.message(StopReason.TOOL_CALLS, new Part.Text("\n"),
                        toolCall("1", "save", "{\"id\":\"7\"}")),
                toolCalls(toolCall("2", "submit_answer", "{\"id\":\"7\"}")))
                .withCapabilities(ModelInfo.Capability.TOOLS))
                .output(Item.class).tools(save()).store(store).build();
        ScriptedModel plain = ScriptedModel.of(text("Two"), text("Three"));
        ScriptedModel withTools = ScriptedModel.of(text("Four"));
        typed.run("a", turn);
        agent(plain).build().run("b", turn);
        assertEquals(List.of(Message.user("a"), assistant("{\"id\":\"7\"}"), Message.user("b")),
                plain.requests().getLast().messages());

        agent(withTools).tools(save()).build().run("c", turn);
        List<Message> sent = withTools.requests().getLast().messages();
        assertEquals(8, sent.size());
        assertEquals(List.of(toolCall("1", "save", "{\"id\":\"7\"}")), sent.get(1).parts(),
                "without the blank text");
    }

    @Test
    void keepsTheSpaceBetweenPartsOfAnAnswer() {
        ScriptedModel model = ScriptedModel.of(ScriptedReply.message(StopReason.COMPLETE,
                new Part.Text("One.", SIGNED), new Part.Text("\n\n"), new Part.Text("Two.")),
                text("Three"));
        agent(model).build().run("a", turn);
        agent(model).instructions("Be brief").build().run("b", turn);
        assertEquals(assistant("One.\n\nTwo."), model.requests().getLast().messages().get(1));
    }

    /** The turn is resumed by an agent whose instructions changed while it was paused. */
    @Test
    void aTurnResumedWithAChangedAgentLeavesOutEarlierReasoning() {
        ScriptedModel model = ScriptedModel.byTurn(THOUGHT,
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Two"));
        Agent<String> before = agent(model).tools(save()).requireApproval("save").build();
        Agent<String> after = agent(model).instructions("Be brief")
                .tools(save()).requireApproval("save").build();
        before.run("a", turn);
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, before.run("b", turn));
        assertEquals(FULL, model.requests().getLast().messages().get(1));

        after.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ben")),
                RunOptions.defaults().allowingChangedAgent());

        assertEquals(PLAIN, model.requests().getLast().messages().get(1));
        JsonNode sent = Spec.record(after, waiting.run())
                .at("/operations/2/attempts/0/changedRequest");
        assertEquals("Be brief", sent.at("/instructions/value").asText(), sent::toString);
        assertEquals(2, sent.path("earlierMessageCount").asInt());
    }

    /** A provider rejects a tool call that has no result, and an answer that says nothing. */
    @Test
    void earlierAnswersCanAlwaysBeSentAgain() {
        ScriptedModel typed = ScriptedModel.of(
                toolCalls(toolCall("9", "submit_answer", "{\"id\":\"7\"}")))
                .withCapabilities(ModelInfo.Capability.TOOLS);
        Agent<Item> first = Agent.builder("typed").model(typed).output(Item.class)
                .store(store).build();
        ScriptedModel model = ScriptedModel.of(ScriptedReply.message(StopReason.COMPLETE,
                new Part.Reasoning("Nothing to add", SIGNED)), text("Two"));
        Agent<String> second = agent(model).tools(save()).build();

        assertEquals(new Item("7"), assertInstanceOf(
                RunResult.Completed.class, first.run("a", turn)).output());
        second.run("b", turn);
        second.run("c", turn);

        List<Message> sent = model.requests().getLast().messages();
        assertEquals(new Message(Message.Role.TOOL, List.of(
                new Part.ToolResult("9", "submit_answer", "Accepted.", false))), sent.get(2));
        assertEquals(List.of(Message.user("b"), Message.user("c")), sent.subList(3, sent.size()));
    }

    @Test
    void agentsThatATurnCallsStayOutOfIt() {
        ScriptedModel inner = ScriptedModel.of(text("In"), text("In again"));
        Agent<String> outer = agent(ScriptedModel.of(
                toolCalls(toolCall("1", "inner", "{\"input\":\"x\"}")), text("One"),
                toolCalls(toolCall("2", "inner", "{\"input\":\"y\"}")), text("Two")))
                .tools(Agent.builder("inner").model(inner).build().asTool("Helps")).build();
        RunId run = outer.run("a", turn).run();
        outer.run("b", turn);

        assertEquals(List.of(Message.user("y")), inner.requests().getLast().messages());
        assertEquals(2, turns().size());
        RunId child = new RunId(
                Spec.record(outer, run).at("/operations/1/childRunId").asText());
        assertFalse(Spec.record(outer, child).path("run").has("conversationId"));
    }

    @Test
    void graphsRefuseAConversation() {
        Graph<Item> graph = Graph.builder("graph", Item.class)
                .step("step", ToolEffect.READ_ONLY, item -> item)
                .start("step").edge("step", Graph.END).store(store).build();
        assertThrows(IllegalArgumentException.class, () -> graph.run(new Item("1"), turn));
        assertTrue(new Conversations(store).read(id).isEmpty());
    }

    /** As many as a deep recursion would not survive. */
    @Test
    void loadsALongConversation() {
        ScriptedModel model = ScriptedModel.byTurn(
                IntStream.range(0, 300).mapToObj(i -> text("ok"))
                        .toArray(ScriptedReply[]::new));
        Agent<String> agent = agent(model).build();
        for (int i = 0; i < 300; i++) {
            agent.run("" + i, turn);
        }
        assertEquals(599, model.requests().getLast().messages().size());
    }

    @Test
    void theInMemoryStoreForgetsAConversationAsAWhole() {
        InMemoryRunStore small = new InMemoryRunStore(6);
        ScriptedModel model = ScriptedModel.byTurn(text("1"), text("2"), text("3"));
        Agent<String> agent = agent(model).store(small).build();
        RunId first = agent.run("a", turn).run();
        agent.run("b", turn);
        // The conversation is older than these runs, but was used after the first.
        for (int i = 0; i < 3; i++) {
            agent.run("other");
        }
        assertTrue(small.exists(first));
        agent.run("other");
        assertFalse(small.exists(first), "the idle conversation was the oldest");
        assertTrue(new Conversations(small).read(id).isEmpty());
        agent.run("c", turn);
        assertEquals(List.of(Message.user("c")), model.requests().getLast().messages());
    }

    @Test
    void theInMemoryStoreKeepsAConversationInUse() {
        InMemoryRunStore small = new InMemoryRunStore(2);
        ScriptedModel model = ScriptedModel.byTurn(text("1"),
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("2"));
        Agent<String> agent = agent(model).tools(save()).requireApproval("save")
                .store(small).build();
        Agent<String> other = agent(ScriptedModel.byTurn(text("x"))).store(small).build();
        RunId first = agent.run("a", turn).run();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("b", turn));
        for (int i = 0; i < 5; i++) {
            other.run("other");
        }
        assertTrue(small.exists(first), "a paused turn needs the ones before it");
        assertInstanceOf(RunResult.Completed.class, agent.resume(waiting.run(),
                List.of(waiting.pending().getFirst().approve("ben"))));
        other.run("other");
        assertFalse(small.exists(first));
        assertFalse(small.exists(waiting.run()));
    }

    /** Resuming a turn uses its conversation, so older runs are forgotten first. */
    @Test
    void theInMemoryStoreCountsAResumeAsUse() {
        InMemoryRunStore small = new InMemoryRunStore(4);
        Agent<String> agent = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("1")))
                .tools(save()).requireApproval("save").store(small).build();
        Agent<String> other = agent(ScriptedModel.byTurn(text("x"))).store(small).build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("a", turn));
        RunId older = other.run("other").run();
        other.run("other");
        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ben")));

        other.run("other");

        assertFalse(small.exists(older));
        assertTrue(small.exists(waiting.run()));
    }

    @Test
    void optionsKeepTheConversation() {
        RunOptions options = turn.withUser("ana").withTenant("acme").withRunId(RunId.random())
                .withEvents(event -> { }).withCancellation(new Cancellation())
                .allowingChangedAgent();
        assertEquals(id, options.conversation());
        assertNull(options.withConversation(null).conversation());
        assertNull(new RunOptions(event -> { }, new Cancellation(), false, null, "a", "b")
                .conversation());
        assertThrows(IllegalArgumentException.class, () -> new ConversationId(" "));
    }

    private static RunOptions cancelled() {
        Cancellation cancelled = new Cancellation();
        cancelled.cancel();
        return RunOptions.defaults().withCancellation(cancelled);
    }

    private AgentBuilder<String> agent(ChatModel model) {
        return Agent.builder("agent").model(model).store(store);
    }

    private static Tool save() {
        return Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> "saved");
    }

    private static Message assistant(String text) {
        return new Message(Message.Role.ASSISTANT, List.of(new Part.Text(text)));
    }

    private List<ConversationTurn> turns() {
        return new Conversations(store).read(id).orElseThrow().turns();
    }

    private static final class Died extends Error {

        private static final long serialVersionUID = 1L;
    }

    /** The store of a process that dies before it saves an entry of this type. */
    private RunStore dyingAt(String type) {
        return new Hooked(store, type, () -> {
            throw new Died();
        }, true);
    }

    /** Does something once, before saving an entry of this type. */
    private RunStore before(String type, Runnable action) {
        return new Hooked(store, type, action, false);
    }

    private static final class Hooked implements RunStore {

        private final RunStore inner;
        private final String type;
        private final Runnable action;
        private final boolean always;
        private boolean reached;

        Hooked(RunStore inner, String type, Runnable action, boolean always) {
            this.inner = inner;
            this.type = type;
            this.action = action;
            this.always = always;
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            boolean here = entries.stream().anyMatch(entry -> entry.type().equals(type));
            if (reached ? always : here) {
                reached = true;
                action.run();
            }
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }
    }
}
