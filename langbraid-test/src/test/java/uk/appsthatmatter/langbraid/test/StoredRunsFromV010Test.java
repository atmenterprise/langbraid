// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/**
 * Runs that LangBraid 0.1.0 stored, read and continued by this version without a migration.
 * {@code compat/v0.1.0-journals.json} was written by the 0.1.0 release, with agents defined
 * exactly as below: a finished run, one paused for approval, one that stopped while a tool ran,
 * one that stopped during a model call, and one that called another agent.
 */
class StoredRunsFromV010Test {

    record Item(String id) {}

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final List<String> saved = new ArrayList<>();

    @Test
    void exportsAFinishedRun() throws IOException {
        RunId run = load("completed");

        JsonNode record = Spec.record(reader(ScriptedModel.of()), run);

        assertEquals("completed", record.at("/run/status").asText());
        assertEquals("\"Found it\"", record.at("/run/output/value").toString());
        assertTrue(RunTimeline.render(reader(ScriptedModel.of()).runRecord(run))
                .contains("lookup"));
    }

    @Test
    void resumesARunPausedForApproval() throws IOException {
        RunId run = load("paused");
        Agent<String> filer = filer(ScriptedModel.byTurn(
                toolCalls(toolCall("c1", "save", "{\"id\":\"7\"}")), text("Filed")));

        RunResult.AwaitingDecision<String> waiting = paused(filer.resume(run));
        PendingDecision pending = waiting.pending().getFirst();
        RunResult<String> done = filer.resume(run, List.of(pending.approve("ana")),
                RunOptions.defaults().withUser("ana").withTenant("acme"));

        assertEquals("Filed", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("7"), saved);
        JsonNode save = null;
        JsonNode record = Spec.record(filer, run);
        assertFalse(record.path("run").has("user"), "0.1.0 didn't know who the run was for");
        assertFalse(record.path("run").has("tenant"));
        for (JsonNode operation : record.path("operations")) {
            if (operation.path("tool").asText().equals("save")) {
                save = operation;
            }
        }
        assertEquals("ana", save.at("/decision/decidedBy").asText(), String.valueOf(save));
    }

    @Test
    void asksBeforeRepeatingASideEffectThatWasRunningWhenTheProcessStopped() throws IOException {
        RunId run = load("crashed-in-tool");
        Agent<String> writer = writer(ScriptedModel.byTurn(
                toolCalls(toolCall("c1", "save_note", "{\"id\":\"3\"}")), text("Saved")));

        RunResult.AwaitingDecision<String> waiting = paused(writer.resume(run));

        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, waiting.pending().getFirst().reason());
        assertTrue(saved.isEmpty());
        RunResult<String> done = writer.resume(run,
                List.of(waiting.pending().getFirst().approve("ana")));
        assertEquals("Saved", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("3"), saved);
    }

    @Test
    void repeatsAModelCallThatWasRunningWhenTheProcessStopped() throws IOException {
        RunId run = load("crashed-in-model-call");
        ScriptedModel model = ScriptedModel.byTurn(
                toolCalls(toolCall("c1", "lookup", "{\"id\":\"1\"}")), text("Found ", "it"));

        RunResult<String> done = reader(model).resume(run);

        assertEquals("Found it", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(2, model.requests().size());
        Spec.record(reader(model), run);
    }

    @Test
    void exportsARunThatCalledAnotherAgent() throws IOException {
        RunId run = load("nested");
        Agent<String> manager = Agent.builder("manager").instructions("Delegate.")
                .model(ScriptedModel.of())
                .tools(reader(ScriptedModel.of()).asTool("Looks things up"))
                .store(store).build();

        JsonNode record = Spec.record(manager, run);
        String child = record.at("/operations/1/childRunId").asText();

        assertEquals("completed", record.at("/run/status").asText());
        assertEquals(run.value(), Spec.record(reader(ScriptedModel.of()), new RunId(child))
                .at("/run/parentRunId").asText());
    }

    private static RunResult.AwaitingDecision<String> paused(RunResult<String> result) {
        if (result instanceof RunResult.AwaitingDecision<String> waiting) {
            return waiting;
        }
        throw new AssertionError("Not paused: " + result);
    }

    private Agent<String> reader(ScriptedModel model) {
        return Agent.builder("reader").instructions("Look things up.").model(model)
                .tools(lookup()).store(store).build();
    }

    private Agent<String> filer(ScriptedModel model) {
        return Agent.builder("filer").instructions("File what you are given.").model(model)
                .tools(save("save")).requireApproval("save").store(store).build();
    }

    private Agent<String> writer(ScriptedModel model) {
        return Agent.builder("writer").instructions("Write notes.").model(model)
                .tools(save("save_note")).store(store).build();
    }

    private static Tool lookup() {
        return Tools.of("lookup", "Looks an item up", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> "item " + item.id());
    }

    private Tool save(String name) {
        return Tools.of(name, "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    saved.add(item.id());
                    return "saved " + item.id();
                });
    }

    /** Puts a scenario's journals in the store, as 0.1.0 wrote them, and returns its run. */
    private RunId load(String scenario) throws IOException {
        JsonNode all;
        try (InputStream in = getClass().getResourceAsStream("/compat/v0.1.0-journals.json")) {
            all = new ObjectMapper().readTree(in);
        }
        JsonNode chosen = all.path(scenario);
        chosen.path("journals").properties().forEach(journal -> {
            List<JournalEntry> entries = new ArrayList<>();
            for (JsonNode entry : journal.getValue()) {
                entries.add(new JournalEntry(entry.path("sequence").asLong(),
                        Instant.parse(entry.path("at").asText()),
                        entry.path("formatVersion").asInt(), entry.path("type").asText(),
                        entry.path("dataJson").asText()));
            }
            store.append(new RunId(journal.getKey()), 0, entries);
        });
        return new RunId(chosen.path("run").asText());
    }
}
