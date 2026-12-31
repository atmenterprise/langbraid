// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Which journal entries are saved together, and which must be saved on their own. */
class JournalWritesTest {

    record Item(String id) {}

    record Answer(int number) {}

    /** Remembers the types of the entries in each append. */
    private static final class Writes implements RunStore {

        private final RunStore inner = new InMemoryRunStore();
        private final List<String> appends = new ArrayList<>();

        @Override
        public synchronized void append(
                RunId run, long expectedSequence, List<JournalEntry> entries) {
            inner.append(run, expectedSequence, entries);
            appends.add(String.join(" ", entries.stream().map(JournalEntry::type).toList()));
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        synchronized List<String> take() {
            List<String> taken = List.copyOf(appends);
            appends.clear();
            return taken;
        }
    }

    private static final RunObservation TRACED = new RunObservation() {
        @Override
        public TraceRef trace() {
            return new TraceRef("trace", "span");
        }
    };

    private final Writes store = new Writes();

    @Test
    void savesEntriesThatBelongTogetherInOneAppend() {
        Agent<String> agent = Agent.builder("agent")
                .model(FallbackModel.of(
                        ScriptedModel.byTurn(failure(true), text("Done")),
                        ScriptedModel.byTurn(toolCalls(
                                toolCall("1", "send", "{\"id\":\"a\"}"),
                                toolCall("2", "send", "{\"id\":\"b\"}")))))
                .tools(tool("send"))
                .requireApproval("send")
                .sequentialTools()
                .observer(segment -> TRACED)
                .store(store)
                .build();

        RunResult.AwaitingDecision<String> paused =
                (RunResult.AwaitingDecision<String>) agent.run("Go");
        assertEquals(List.of(
                "run_started trace_recorded",
                "model_call_started",
                "model_attempt_started",
                "model_attempt_failed model_fallback",
                "model_attempt_started",
                "model_call_finished",
                "tool_requested tool_requested",
                // The decisions are reported in between.
                "decision_requested decision_requested",
                "run_paused"), store.take());

        List<Decision> decisions = paused.pending().stream()
                .map(pending -> pending.approve("ann")).toList();
        assertInstanceOf(RunResult.Completed.class, agent.resume(paused.run(), decisions));
        assertEquals(List.of(
                "run_resumed trace_recorded decision_made decision_made",
                "tool_started",
                "tool_finished",
                "tool_started",
                "tool_finished",
                "message_added model_call_started",
                "model_attempt_started",
                "model_call_finished",
                "run_finished"), store.take());
    }

    @Test
    void savesARepairRequestWithTheNextCall() {
        Agent<Answer> agent = Agent.builder("agent")
                .model(ScriptedModel.of(text("nonsense"), text("{\"number\":1}")))
                .output(Answer.class)
                .store(store)
                .build();
        assertEquals(new Answer(1), agent.call("Go"));
        assertEquals(List.of(
                "run_started",
                "model_call_started",
                "model_attempt_started",
                "model_call_finished",
                "message_added model_call_started",
                "model_attempt_started",
                "model_call_finished",
                "run_finished"), store.take());
    }

    /** The tools' results must not be lost if the run stops before the next model call. */
    @Test
    void savesTheLastMessageWhenTheRunStopsBeforeTheNextCall() {
        Agent<String> agent = Agent.builder("agent")
                .model(ScriptedModel.of(
                        toolCalls(toolCall("1", "send", "{\"id\":\"a\"}")), text("Done")))
                .tools(tool("send"))
                .limits(Limits.defaults().withMaxTokens(1))
                .store(store)
                .build();
        assertInstanceOf(RunResult.LimitReached.class, agent.run("Go"));
        List<String> appends = store.take();
        assertEquals("message_added run_finished", appends.getLast());
    }

    private static Tool tool(String name) {
        return Tools.of(name, "Does " + name, Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> "ok");
    }
}
