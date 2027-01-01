// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.test.StoredRuns.Found;
import uk.appsthatmatter.langbraid.test.StoredRuns.Order;

/**
 * Runs that LangBraid 0.1.1 stored, read and finished by this version without a migration. Its
 * journals are in {@code compat/v0.1.1-journals.json}, made by {@link StoredRuns}.
 *
 * <p>{@code compat/run-rolling.sh} runs this test the other way round too: with the 0.1.1 release,
 * on journals that this version wrote.
 */
class StoredRunsFromV011Test {

    private final StoredRunsFile file = StoredRunsFile.read();
    private final InMemoryRunStore store = new InMemoryRunStore();
    private final StoredRuns runs = new StoredRuns(store);

    static List<String> scenarios() {
        return StoredRuns.names();
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void exportsTheSameRecordAsTheVersionThatWroteTheRun(String scenario) {
        RunId run = file.load(scenario, store);

        for (RunId each : file.journals(scenario).keySet()) {
            JsonNode record = Spec.record(runs.filer(), each);
            if (each.equals(run)) {
                assertEquals(file.record(scenario), record);
            }
            Spec.check("run-graph",
                    RunGraph.of(runs.filer().runRecord(each)).toJson());
            assertTrue(!RunTimeline.render(runs.filer().runRecord(each)).isBlank());
        }
    }

    @Test
    void returnsTheResultOfAFinishedRun() {
        ScriptedModel model = ScriptedModel.of();

        RunResult<String> done = runs.reader(model).resume(load("completed"));

        assertEquals("Found it", output(done));
        assertEquals(new Usage(20, 10), done.usage());
        assertEquals(List.of(), model.requests());
    }

    @Test
    void returnsATypedResultWithItsCost() {
        RunResult<Found> done = runs.pricedReader().resume(load("completed-with-cost"));

        assertEquals(new Found("It"), output(done));
        JsonNode record = Spec.record(runs.pricedReader(), done.run());
        assertEquals("USD", record.at("/run/cost/currency").asText());
        assertEquals(0.00021, record.at("/run/cost/amount").asDouble());
    }

    @Test
    void returnsTheLimitThatARunReached() {
        RunResult<String> stopped = runs.limitedReader().resume(load("stopped-at-a-limit"));

        assertEquals(Limit.MODEL_CALLS,
                assertInstanceOf(RunResult.LimitReached.class, stopped).limit());
    }

    @Test
    void finishesARunPausedForApproval() {
        Agent<String> filer = runs.filer();
        RunResult<String> waiting = filer.resume(load("paused"));
        assertEquals(PendingDecision.Reason.APPROVAL_REQUIRED, pending(waiting).reason());

        RunResult<String> done = filer.resume(waiting.run(), StoredRuns.approveAll(waiting));

        assertEquals("Filed", output(done));
        assertEquals(new Usage(20, 10), done.usage());
        assertEquals(List.of("saved 7"), runs.effects);
        Spec.record(filer, done.run());
    }

    @Test
    void finishesARunThatStoppedAfterItWasResumed() {
        RunResult<String> done =
                runs.filer().resume(load("resumed-then-stopped-in-model-call"));

        assertEquals("Filed", output(done));
        assertEquals(List.of(), runs.effects, "the other version had saved it");
        Spec.record(runs.filer(), done.run());
    }

    @Test
    void asksBeforeRepeatingASideEffectThatWasRunning() {
        Agent<String> writer = runs.writer();
        RunResult<String> waiting = writer.resume(load("stopped-in-tool"));
        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending(waiting).reason());
        assertEquals(List.of(), runs.effects);

        RunResult<String> done = writer.resume(waiting.run(), StoredRuns.approveAll(waiting));

        assertEquals("Saved", output(done));
        assertEquals(List.of("saved 3"), runs.effects);
        Spec.record(writer, done.run());
    }

    @Test
    void repeatsAModelCallThatWasRunning() {
        ScriptedModel model = StoredRuns.lookupThenAnswer();

        RunResult<String> done = runs.reader(model).resume(load("stopped-in-model-call"));

        assertEquals("Found it", output(done));
        assertEquals(1, model.requests().size(), "only the call without an answer");
        Spec.record(runs.reader(model), done.run());
    }

    @Test
    void finishesRunsThatCalledAnotherAgent() {
        Agent<String> delegating = runs.manager(runs.reader(StoredRuns.lookupThenAnswer()));
        assertEquals("Done", output(delegating.resume(load("nested"))));
        RunResult<String> stopped =
                delegating.resume(load("nested-stopped-in-model-call"));
        assertEquals("Done", output(stopped));
        assertEquals(new Usage(40, 20), stopped.usage(), "with the nested run's");

        Agent<String> filing = runs.manager(runs.filer());
        RunResult<String> waiting = filing.resume(load("nested-paused"));
        assertEquals("filer", pending(waiting).askedBy());
        assertEquals("Done",
                output(filing.resume(waiting.run(), StoredRuns.approveAll(waiting))));
        assertEquals(List.of("saved 7"), runs.effects);
    }

    @Test
    void finishesGraphsInEveryState() {
        Graph<Order> orders = runs.allOrders();
        Order sent = new Order("tea", List.of("Two", "checked", "sent"));
        assertEquals(sent, output(orders.resume(load("graph"))));
        assertEquals(List.of(), runs.effects);

        // A step that was running and may have had its effect.
        RunResult<Order> waiting = orders.resume(load("graph-stopped-in-step"));
        assertEquals(PendingDecision.Reason.OUTCOME_UNKNOWN, pending(waiting).reason());
        assertEquals(sent,
                output(orders.resume(waiting.run(), StoredRuns.approveAll(waiting))));
        assertEquals(List.of("sent tea"), runs.effects);

        finish(runs.approvedOrders(), "graph-paused", sent, "sent tea");
        finish(runs.filing(), "graph-paused-in-agent", new Order("7", List.of("Filed")),
                "saved 7");
        finish(runs.branches(), "graph-paused-in-branch",
                new Order("tea", List.of("published", "indexed")), "published tea");
    }

    private void finish(Graph<Order> graph, String scenario, Order expected, String effect) {
        runs.effects.clear();
        RunResult<Order> waiting = graph.resume(load(scenario));
        assertEquals(PendingDecision.Reason.APPROVAL_REQUIRED, pending(waiting).reason());
        assertEquals(List.of(), runs.effects);
        assertEquals(expected,
                output(graph.resume(waiting.run(), StoredRuns.approveAll(waiting))));
        assertEquals(List.of(effect), runs.effects);
        Spec.record(graph, waiting.run());
    }

    @Test
    void finishesAnAgentThatCalledAGraph() {
        Agent<String> clerk = runs.clerk();
        RunResult<String> waiting = clerk.resume(load("graph-as-tool-paused"));

        RunResult<String> done = clerk.resume(waiting.run(), StoredRuns.approveAll(waiting));

        assertEquals("Ordered", output(done));
        assertEquals(List.of("sent tea"), runs.effects);
    }

    private RunId load(String scenario) {
        return file.load(scenario, store);
    }

    private static <T> T output(RunResult<T> result) {
        if (result instanceof RunResult.Completed<T> done) {
            return done.output();
        }
        throw new AssertionError("Not completed: " + result);
    }

    private static PendingDecision pending(RunResult<?> result) {
        if (result instanceof RunResult.AwaitingDecision<?> waiting
                && waiting.pending().size() == 1) {
            return waiting.pending().getFirst();
        }
        throw new AssertionError("Not waiting for one decision: " + result);
    }
}
