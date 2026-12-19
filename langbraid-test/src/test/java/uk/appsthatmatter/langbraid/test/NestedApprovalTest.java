// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** An agent used as a tool pauses for approval, and its caller pauses with it. */
@Timeout(10)
class NestedApprovalTest {

    record Note(String title) {}

    private final RunStore store = new InMemoryRunStore();
    private final List<String> saved = new CopyOnWriteArrayList<>();
    private final List<String> looked = new CopyOnWriteArrayList<>();

    private final Tool save = Tools.of("save", "Save a note", Note.class, ToolEffect.SIDE_EFFECT,
            (note, context) -> {
                saved.add(note.title());
                return "saved";
            });
    private final Tool look = Tools.of("look", "Look something up", Note.class,
            ToolEffect.READ_ONLY, (note, context) -> {
                looked.add(note.title());
                return "found";
            });

    /** Saves a note, after approval, then answers with what the tool said. */
    private Agent<String> writer() {
        return Agent.builder("writer")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("w1", "save", "{\"title\":\"Archiving\"}")),
                        text("Writer done")))
                .tools(save)
                .requireApproval("save")
                .store(store)
                .build();
    }

    /** Calls the writer and looks something up at the same time. */
    private Agent<String> main(Agent<String> writer, ScriptedModel model) {
        return Agent.builder("main")
                .model(model)
                .tools(writer.asTool("Writes and saves notes"), look)
                .store(store)
                .build();
    }

    private static ScriptedModel mainModel() {
        return ScriptedModel.byTurn(
                toolCalls(toolCall("m1", "writer", "{\"input\":\"Write about archiving\"}"),
                        toolCall("m2", "look", "{\"title\":\"archiving\"}")),
                text("Main done"));
    }

    @Test
    void pausesWithTheNestedAgentAndResumesIt() {
        ScriptedModel model = mainModel();
        Agent<String> main = main(writer(), model);
        Events events = new Events();

        RunResult.AwaitingDecision<String> waiting = paused(main.run("Go", events));

        PendingDecision pending = waiting.pending().getFirst();
        assertEquals(1, waiting.pending().size());
        assertEquals("save", pending.toolName());
        assertEquals("writer", pending.askedBy());
        assertEquals(List.of("archiving"), looked);
        assertEquals(List.of(), saved);
        JsonNode call = Spec.record(main, waiting.run()).at("/operations/1");
        assertEquals("writer", call.get("tool").asText());
        assertEquals("awaiting_decision", call.get("status").asText());
        RunId child = new RunId(call.get("childRunId").asText());
        // The decision belongs to the writer's run, which is not the caller's.
        assertEquals(child.value() + "/2", pending.callId());
        assertEquals("awaiting_decision", Spec.record(main, child).at("/run/status").asText());

        // Asking again changes nothing.
        RunResult.AwaitingDecision<String> again = paused(main.resume(waiting.run()));
        assertEquals(waiting.pending(), again.pending());

        RunResult<String> done = main.resume(waiting.run(), List.of(pending.approve("ana")));

        assertEquals("Main done", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("Archiving"), saved);
        assertEquals(List.of("archiving"), looked, "The read-only tool ran once");
        assertEquals("Writer done", resultOf(model, "writer"));
        JsonNode decided = Spec.record(main, child).at("/operations/1/decision");
        assertEquals("ana", decided.get("decidedBy").asText());
        assertEquals("succeeded",
                Spec.record(main, waiting.run()).at("/operations/1/status").asText());
        assertEquals(2, model.requests().size(), "The caller's model is not asked again");
    }

    @Test
    void passesARejectionToTheNestedAgent() {
        ScriptedModel model = mainModel();
        Agent<String> main = main(writer(), model);
        RunResult.AwaitingDecision<String> waiting = paused(main.run("Go"));

        RunResult<String> done = main.resume(waiting.run(),
                List.of(waiting.pending().getFirst().reject("ana", "not now")));

        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(List.of(), saved);
        assertEquals("Writer done", resultOf(model, "writer"));
    }

    @Test
    void checksDecisionsBeforeChangingAnything() {
        Agent<String> main = main(writer(), mainModel());
        RunResult.AwaitingDecision<String> waiting = paused(main.run("Go"));
        PendingDecision pending = waiting.pending().getFirst();
        int entries = store.read(waiting.run()).size();

        assertThrows(IllegalArgumentException.class, () -> main.resume(waiting.run(),
                List.of(new PendingDecision("nope", "save", "{}",
                        PendingDecision.Reason.APPROVAL_REQUIRED).approve("ana"))));
        assertThrows(IllegalArgumentException.class, () -> main.resume(waiting.run(),
                List.of(pending.approve("ana"), pending.approve("bo"))));
        assertThrows(IllegalArgumentException.class, () -> main.resume(waiting.run(),
                List.of(pending.replaceArguments("ana", "{\"title\":1}"))));

        assertEquals(entries, store.read(waiting.run()).size());
        assertInstanceOf(RunResult.Completed.class,
                main.resume(waiting.run(), List.of(pending.approve("ana"))));
    }

    @Test
    void reachesAnAgentTwoLevelsDown() {
        Agent<String> editor = Agent.builder("editor")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("e1", "writer", "{\"input\":\"Write it\"}")),
                        text("Editor done")))
                .tools(writer().asTool("Writes and saves notes"))
                .store(store)
                .build();
        Agent<String> main = Agent.builder("main")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("m1", "editor", "{\"input\":\"Edit it\"}")),
                        text("Main done")))
                .tools(editor.asTool("Edits notes"))
                .store(store)
                .build();

        RunResult.AwaitingDecision<String> waiting = paused(main.run("Go"));
        assertEquals("save", waiting.pending().getFirst().toolName());

        RunResult<String> done = main.resume(waiting.run(),
                List.of(waiting.pending().getFirst().replaceArguments("ana",
                        "{\"title\":\"Archiving, revised\"}")));

        assertEquals("Main done", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("Archiving, revised"), saved);
    }

    @Test
    void anApprovalOfTheCallItselfComesFirst() {
        ScriptedModel model = mainModel();
        Agent<String> main = Agent.builder("main")
                .model(model)
                .tools(writer().asTool("Writes and saves notes"), look)
                .requireApproval("writer")
                .store(store)
                .build();

        RunResult.AwaitingDecision<String> first = paused(main.run("Go"));
        assertEquals("writer", first.pending().getFirst().toolName());
        RunResult.AwaitingDecision<String> second = paused(
                main.resume(first.run(), List.of(first.pending().getFirst().approve("ana"))));
        assertEquals("save", second.pending().getFirst().toolName());
        RunResult<String> done =
                main.resume(first.run(), List.of(second.pending().getFirst().approve("ana")));

        assertInstanceOf(RunResult.Completed.class, done);
        assertEquals(List.of("Archiving"), saved);
    }

    @SuppressWarnings("unchecked")
    private static RunResult.AwaitingDecision<String> paused(RunResult<String> result) {
        return assertInstanceOf(RunResult.AwaitingDecision.class, result);
    }

    /** The result the model received for a tool. */
    private static String resultOf(ScriptedModel model, String tool) {
        for (Part part : model.requests().getLast().messages().getLast().parts()) {
            if (part instanceof Part.ToolResult result && result.toolName().equals(tool)) {
                return result.content();
            }
        }
        throw new AssertionError("No result for " + tool);
    }
}
