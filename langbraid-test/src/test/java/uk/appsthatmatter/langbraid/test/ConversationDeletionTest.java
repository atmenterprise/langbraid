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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Deletes conversations. {@code RunStoreContract} stops a deletion at every write. */
@Timeout(10)
class ConversationDeletionTest {

    record Item(String id) {}

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final Conversations conversations = new Conversations(store);
    private final ConversationId id = ConversationId.random();
    private final RunOptions turn = RunOptions.defaults().withConversation(id);

    @Test
    void theIdStartsANewConversationAfterwards() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Agent<String> agent = agent(model).build();
        RunId first = agent.run("a", turn).run();
        RunId other = agent(ScriptedModel.of(text("Other"))).build().run("other").run();

        conversations.delete(id);

        assertFalse(store.exists(first));
        assertTrue(store.exists(other));
        assertTrue(conversations.read(id).isEmpty());
        agent.run("b", turn);
        assertEquals(List.of(Message.user("b")), model.requests().getLast().messages());
        conversations.delete(ConversationId.random());
    }

    @Test
    void refusesWhileTheLatestTurnIsPaused() {
        Agent<String> agent = agent(ScriptedModel.of(
                text("One"), toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Two")))
                .tools(save()).requireApproval("save").build();
        RunId first = agent.run("a", turn).run();
        RunId paused = agent.run("b", turn).run();
        List<RunId> deleted = new ArrayList<>();

        ConversationBusyException busy = assertThrows(ConversationBusyException.class,
                () -> conversations.delete(id, deleted::add));

        assertEquals(paused, busy.run());
        assertTrue(busy.isPaused());
        assertEquals(List.of(), deleted);
        assertTrue(store.exists(first));
        agent.resume(paused, List.of(((RunResult.AwaitingDecision<String>) agent.resume(paused))
                .pending().getFirst().approve("ana")));
        conversations.delete(id, deleted::add);
        assertEquals(List.of(paused, first), deleted, "the latest first");
    }

    @Test
    void refusesWhileTheLatestTurnIsRunning() {
        List<ConversationBusyException> refused = new ArrayList<>();
        Agent<String> agent = agent(ScriptedModel.of((request, onDelta) -> {
            refused.add(assertThrows(ConversationBusyException.class,
                    () -> conversations.delete(id)));
            return text("One").respond(request, onDelta);
        })).build();

        assertInstanceOf(RunResult.Completed.class, agent.run("a", turn));

        assertFalse(refused.getFirst().isPaused());
        conversations.delete(id);
    }

    @Test
    void refusesAStoreThatCannotDeleteBeforeAnythingChanges() {
        RunStore keeping = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                store.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };
        Agent<String> agent = agent(ScriptedModel.of(text("One"), text("Two")))
                .store(keeping).build();
        agent.run("a", turn);

        assertThrows(UnsupportedOperationException.class,
                () -> new Conversations(keeping).delete(id));

        assertInstanceOf(RunResult.Completed.class, agent.run("b", turn));
    }

    /** Its process could be slow rather than dead. It must not start once it is deleted. */
    @Test
    void aTurnThatNeverStartedCannotStartOnceDeleted() {
        ScriptedModel model = ScriptedModel.of(text("One"));
        RunId slow = RunId.random();
        List<RunId> deleted = new ArrayList<>();
        RunStore deleting = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                if (run.equals(slow)) {
                    conversations.delete(id, deleted::add);
                }
                store.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };

        assertThrows(ConflictException.class, () -> agent(model).store(deleting).build()
                .run("a", turn.withRunId(slow)));

        assertEquals(List.of(slow), deleted);
        assertEquals(0, model.requests().size());
        assertTrue(conversations.read(id).isEmpty());
        assertThrows(ConflictException.class,
                () -> agent(model).build().run("a", turn.withRunId(slow)));
    }

    private AgentBuilder<String> agent(ChatModel model) {
        return Agent.builder("agent").model(model).store(store);
    }

    private static Tool save() {
        return Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> "saved");
    }
}
