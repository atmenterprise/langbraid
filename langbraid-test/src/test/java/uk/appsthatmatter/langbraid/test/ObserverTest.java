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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.observe.Segment;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

@Timeout(10)
class ObserverTest {

    @Test
    void aFailingObserverNeverAffectsTheRun() {
        RunObserver broken = segment -> {
            throw new IllegalStateException("telemetry is down");
        };
        RunObservation brokenCalls = new RunObservation() {
            @Override
            public TraceRef trace() {
                throw new IllegalStateException("no trace");
            }

            @Override
            public ModelCallObservation modelCallStarted(
                    String callId, ModelInfo model, ChatRequest request) {
                throw new IllegalStateException("no model calls");
            }

            @Override
            public void segmentEnded(RunEvent.RunStatus status, Usage usage, Throwable failure) {
                throw new IllegalStateException("no end");
            }
        };
        for (RunObserver observer : List.of(broken, segment -> brokenCalls)) {
            Agent<String> agent = Agent.builder("a")
                    .model(ScriptedModel.of(text("Hello")))
                    .observer(observer)
                    .build();
            assertEquals("Hello", agent.call("Hi"));
        }
    }

    @Test
    void recordsTheTraceOfEachSegment() {
        List<Segment> segments = new CopyOnWriteArrayList<>();
        AtomicInteger traces = new AtomicInteger();
        RunObserver observer = segment -> {
            segments.add(segment);
            String id = "%032x".formatted(traces.incrementAndGet());
            return new RunObservation() {
                @Override
                public TraceRef trace() {
                    return new TraceRef(id, "%016x".formatted(1));
                }
            };
        };
        Agent<String> agent = Agent.builder("writer")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "save", "{}")), text("Saved")))
                .tools(Tools.of("save", "Save", Empty.class, ToolEffect.SIDE_EFFECT,
                        (in, context) -> "ok"))
                .requireApproval("save")
                .observer(observer)
                .build();
        RunResult.AwaitingDecision<?> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, agent.run("Save"));
        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));

        assertEquals(2, segments.size());
        assertFalse(segments.get(0).isResumed());
        assertEquals(List.of(new TraceRef("%032x".formatted(1), "%016x".formatted(1))),
                segments.get(1).earlier());
        JsonNode record = Spec.record(agent, waiting.run());
        assertEquals("%032x".formatted(2), record.at("/run/traceIds/1").asText());
        assertTrue(RunTimeline.render(agent.runRecord(waiting.run())).contains("Traces: "));
    }

    record Empty() {}
}
