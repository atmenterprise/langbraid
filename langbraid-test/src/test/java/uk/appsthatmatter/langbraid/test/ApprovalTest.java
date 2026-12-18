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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

@Timeout(10)
class ApprovalTest {

    record Note(String title) {}

    private final RunStore store = new InMemoryRunStore();
    private final List<String> saved = new CopyOnWriteArrayList<>();
    private final List<String> looked = new CopyOnWriteArrayList<>();

    private static final ScriptedReply LOOK_AND_SAVE = toolCalls(
            toolCall("1", "lookup", "{\"title\":\"Archiving\"}"),
            toolCall("2", "save_note", "{\"title\":\"Archiving\"}"));

    private AgentBuilder<String> writer(ScriptedModel model) {
        return Agent.builder("writer")
                .model(model)
                .instructions("Write and save a note.")
                .tools(Tools.of("lookup", "Look a title up", Note.class, ToolEffect.READ_ONLY,
                                (note, context) -> {
                                    looked.add(note.title());
                                    return "found";
                                }),
                        Tools.of("save_note", "Save a note", Note.class, ToolEffect.SIDE_EFFECT,
                                (note, context) -> {
                                    saved.add(note.title());
                                    return "saved " + note.title();
                                }))
                .requireApproval("save_note")
                .store(store);
    }

    private Agent<String> writer() {
        return writer(ScriptedModel.byTurn(LOOK_AND_SAVE, text("Saved it"))).build();
    }

    @Test
    void pausesUntilAPersonApproves() {
        Events events = new Events();
        RunResult<String> result = writer().run("Write about archiving", events);

        RunResult.AwaitingDecision<String> waiting = paused(result);
        PendingDecision pending = waiting.pending().getFirst();
        assertEquals("save_note", pending.toolName());
        assertEquals("{\"title\":\"Archiving\"}", pending.argumentsJson());
        assertEquals(PendingDecision.Reason.APPROVAL_REQUIRED, pending.reason());
        assertEquals(List.of("Archiving"), looked, "tools without approval run first");
        assertEquals(List.of(), saved);
        assertTrue(events.summary().containsAll(
                List.of("decide save_note", "finished AWAITING_DECISION")), events.summary()::toString);

        // A new agent, as another process would build, finishes the run.
        ScriptedModel model = ScriptedModel.byTurn(LOOK_AND_SAVE, text("Saved it"));
        Events resumed = new Events();
        RunResult<String> done = writer(model).build().resume(
                waiting.run(), List.of(pending.approve("ann")), RunOptions.defaults().withEvents(resumed));

        assertEquals("Saved it", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("Archiving"), saved);
        assertEquals(List.of("Archiving"), looked, "finished tools don't run again");
        assertEquals(1, model.requests().size(), "earlier model calls aren't repeated");
        assertEquals("started writer", events.summary().getFirst());
        assertEquals("resumed writer", resumed.summary().getFirst());

        JsonNode record = Spec.record(writer(), waiting.run());
        JsonNode save = record.at("/operations/2");
        assertEquals("succeeded", save.path("status").asText());
        assertEquals("approved", save.at("/decision/outcome").asText());
        assertEquals("ann", save.at("/decision/decidedBy").asText());
        assertTrue(RunTimeline.render(writer().runRecord(waiting.run())).contains("approved by ann"));
    }

    @Test
    void tellsTheModelWhyACallWasRejected() {
        ScriptedModel model = ScriptedModel.byTurn(LOOK_AND_SAVE, text("Not saved"));
        Agent<String> agent = writer(model).build();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));

        Events events = new Events();
        RunResult<String> done = agent.resume(waiting.run(),
                List.of(waiting.pending().getFirst().reject("ann", "wrong customer")),
                RunOptions.defaults().withEvents(events));

        assertEquals("Not saved", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of(), saved);
        assertTrue(events.summary().contains("tool save_note rejected"));
        Part.ToolResult result = (Part.ToolResult) model.requests().getLast()
                .messages().getLast().parts().get(1);
        assertTrue(result.error());
        assertTrue(result.content().contains("wrong customer"), result.content());
        JsonNode save = Spec.record(agent, waiting.run()).at("/operations/2");
        assertEquals("rejected", save.path("status").asText());
        assertEquals("wrong customer", save.at("/decision/reason/value").asText());
    }

    @Test
    void runsWithReplacedArgumentsOnlyIfTheyAreValid() {
        Agent<String> agent = writer();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));
        PendingDecision pending = waiting.pending().getFirst();
        int entries = store.read(waiting.run()).size();

        assertThrows(IllegalArgumentException.class, () -> agent.resume(waiting.run(),
                List.of(pending.replaceArguments("ann", "{\"name\":\"x\"}"))));
        assertEquals(entries, store.read(waiting.run()).size(), "nothing is written");

        agent.resume(waiting.run(),
                List.of(pending.replaceArguments("ann", "{\"title\":\"Retention\"}")));
        assertEquals(List.of("Retention"), saved);
        JsonNode save = Spec.record(agent, waiting.run()).at("/operations/2");
        assertEquals("Archiving", save.at("/decision/originalArguments/value/title").asText());
        assertEquals("Retention", save.at("/arguments/value/title").asText());
    }

    @Test
    void showsWhatARunIsWaitingForWithoutChangingIt() {
        Agent<String> agent = writer();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));
        int entries = store.read(waiting.run()).size();

        RunResult.AwaitingDecision<String> again = paused(agent.resume(waiting.run()));

        assertEquals(waiting.pending(), again.pending());
        assertEquals(entries, store.read(waiting.run()).size());
    }

    @Test
    void pausesAgainUntilEveryCallIsDecided() {
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("1", "save_note", "{\"title\":\"A\"}"),
                        toolCall("2", "save_note", "{\"title\":\"B\"}")),
                text("Both saved"));
        Agent<String> agent = writer(model).build();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));
        assertEquals(2, waiting.pending().size());

        RunResult.AwaitingDecision<String> still = paused(agent.resume(
                waiting.run(), List.of(waiting.pending().get(1).approve("ann"))));
        assertEquals(List.of("B"), saved);
        assertEquals(List.of(waiting.pending().get(0)), still.pending());

        RunResult<String> done = agent.resume(
                waiting.run(), List.of(still.pending().getFirst().approve("bob")));
        assertEquals("Both saved", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("B", "A"), saved);
    }

    @Test
    void refusesDecisionsThatDontMatchAPendingCall() {
        Agent<String> agent = writer();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));
        PendingDecision pending = waiting.pending().getFirst();
        PendingDecision other = new PendingDecision(
                "unknown", "save_note", "{}", PendingDecision.Reason.APPROVAL_REQUIRED);

        assertThrows(IllegalArgumentException.class,
                () -> agent.resume(waiting.run(), List.of(other.approve("ann"))));
        assertThrows(IllegalArgumentException.class, () -> agent.resume(
                waiting.run(), List.of(pending.approve("ann"), pending.approve("bob"))));
        assertThrows(IllegalArgumentException.class, () -> pending.approve(" "));
        assertThrows(IllegalArgumentException.class, () -> agent.resume(RunId.random()));
    }

    @Test
    void returnsTheResultOfAFinishedRunAgain() {
        Agent<String> agent = writer();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));
        RunResult<String> done =
                agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));

        assertEquals(done.usage(), agent.resume(waiting.run()).usage());
        assertEquals("Saved it",
                assertInstanceOf(RunResult.Completed.class, agent.resume(waiting.run())).output());
        assertEquals(List.of("Archiving"), saved);
    }

    @Test
    void refusesToResumeWithAChangedAgentUnlessAllowed() {
        RunResult.AwaitingDecision<String> waiting = paused(writer().run("Write"));
        Agent<String> changed = writer(ScriptedModel.byTurn(LOOK_AND_SAVE, text("Saved")))
                .instructions("Write and save a short note.")
                .build();
        List<Decision> approve = List.of(waiting.pending().getFirst().approve("ann"));

        assertThrows(ChangedAgentException.class, () -> changed.resume(waiting.run(), approve));
        assertEquals(List.of(), saved);

        changed.resume(waiting.run(), approve, RunOptions.defaults().allowingChangedAgent());
        assertEquals(List.of("Archiving"), saved);
        JsonNode call = Spec.record(changed, waiting.run()).at("/operations/3");
        assertEquals("Write and save a short note.",
                call.at("/attempts/0/changedRequest/instructions/value").asText());
    }

    @Test
    void checksApprovalSettings() {
        AgentBuilder<String> unknownTool =
                Agent.builder("a").model(ScriptedModel.of()).requireApproval("missing");
        assertThrows(IllegalArgumentException.class, unknownTool::build);
        assertThrows(IllegalStateException.class, () -> writer().asTool("Writes notes"));
    }

    @Test
    void limitsCountEveryPartOfTheRun() {
        Agent<String> agent = writer(ScriptedModel.byTurn(LOOK_AND_SAVE, text("Saved it")))
                .limits(Limits.defaults().withMaxModelCalls(1))
                .build();
        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Write"));

        RunResult<String> stopped =
                agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));

        assertEquals(Limit.MODEL_CALLS,
                assertInstanceOf(RunResult.LimitReached.class, stopped).limit());
    }

    @Test
    void redactingARecordDoesNotAffectResuming() {
        Agent<String> writer = writer();
        RunResult.AwaitingDecision<String> waiting = paused(writer.run("Write about archiving"));

        String redacted = new RunRecordExporter(store)
                .export(waiting.run(), (field, tool) -> Optional.of("private")).toJson();
        assertFalse(redacted.contains("Archiving"));

        RunResult<String> done = writer.resume(
                waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));
        RunResult.Completed<?> completed = assertInstanceOf(RunResult.Completed.class, done);
        assertEquals("Saved it", completed.output());
        assertEquals(List.of("Archiving"), saved);
    }

    @SuppressWarnings("unchecked")
    private static RunResult.AwaitingDecision<String> paused(RunResult<String> result) {
        return assertInstanceOf(RunResult.AwaitingDecision.class, result);
    }
}
