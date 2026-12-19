// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.GraphBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.record.RunGraph;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

@Timeout(10)
class GraphTest {

    record Review(String topic, String draft, int attempts, List<String> notes) {

        Review(String topic) {
            this(topic, "", 0, List.of());
        }

        String prompt() {
            return "Write about " + topic;
        }

        Review withDraft(String text) {
            return new Review(topic, text, attempts + 1, notes);
        }

        Review note(String note) {
            List<String> more = new ArrayList<>(notes);
            more.add(note);
            return new Review(topic, draft, attempts, more);
        }

        boolean accepted() {
            return draft.contains("good");
        }
    }

    record Item(String id) {}

    private final RunStore store = new InMemoryRunStore();
    private final List<String> effects = new CopyOnWriteArrayList<>();

    private static Agent<String> writer(ScriptedReply... replies) {
        return Agent.builder("writer")
                .model(ScriptedModel.of(replies))
                .instructions("Write a short draft.")
                .build();
    }

    /** The graph from the plan: write, check, and write again until the draft is accepted. */
    private Graph<Review> review(Agent<String> writer) {
        return Graph.builder("review", Review.class)
                .agent("write", writer, Review::prompt, Review::withDraft)
                .step("check", ToolEffect.READ_ONLY, review -> review.note("checked"))
                .start("write")
                .edge("write", "check")
                .route("check", review -> review.accepted() ? Graph.END : "write",
                        "write", Graph.END)
                .maxSteps(10)
                .store(store)
                .build();
    }

    @Test
    void followsRoutesUntilTheGraphEnds() {
        Graph<Review> graph = review(writer(text("a weak draft"), text("a good draft")));
        Events events = new Events();

        RunResult<Review> result = graph.run(new Review("archiving"), events);

        Review done = (Review) assertInstanceOf(RunResult.Completed.class, result).output();
        assertEquals(new Review("archiving", "a good draft", 2, List.of("checked", "checked")),
                done);
        assertEquals(new Usage(20, 10), result.usage(), "the agents' usage counts");
        assertEquals("started review", events.summary().getFirst());
        assertEquals(List.of("step write", "step write -> check", "step check",
                        "step check -> write", "step write", "step write -> check",
                        "step check", "step check -> END"),
                events.summary().stream().filter(line -> line.startsWith("step ")).toList());
        assertEquals("finished COMPLETED", events.summary().getLast());
        assertTrue(events.summary().contains("started writer"), "the agents' events too");

        JsonNode record = Spec.record(graph, result.run());
        assertEquals("review", record.at("/run/graph/name").asText());
        assertEquals("archiving", record.at("/run/input/value/topic").asText());
        assertEquals("a good draft", record.at("/run/output/value/draft").asText());
        JsonNode operations = record.get("operations");
        assertEquals(4, operations.size());
        assertEquals("0:write", operations.at("/0/path").asText());
        assertEquals("check", operations.at("/0/next").asText());
        assertEquals("3:check", operations.at("/3/path").asText());
        assertEquals("END", operations.at("/3/next").asText());
        assertEquals(operations.at("/1/id"), operations.at("/2/causedBy/0"));

        RunId childRun = new RunId(operations.at("/2/childRunId").asText());
        JsonNode child = Spec.check("run-record", graph.runRecord(childRun).toJson());
        assertEquals(result.run().value(), child.at("/run/parentRunId").asText());
        assertEquals("Write about archiving",
                child.at("/conversation/messages/0/parts/0/text/value").asText());

        String timeline = RunTimeline.render(graph.runRecord(result.run()));
        assertTrue(timeline.contains("by graph review: completed"), timeline);
        assertTrue(timeline.contains("step check: succeeded"), timeline);
        assertTrue(timeline.contains("routed     to END from the output, of write, END"), timeline);
        RunGraph runGraph = RunGraph.of(graph.runRecord(result.run()));
        assertEquals(List.of("write", "check", "write", "check"),
                runGraph.nodes().stream().map(RunGraph.Node::label).toList());
        Spec.check("run-graph", runGraph.toJson());
    }

    @Test
    void stopsAtItsStepLimit() {
        Graph<Review> graph = Graph.builder("loop", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review.note("again"))
                .start("check")
                .route("check", review -> "check", "check", Graph.END)
                .maxSteps(3)
                .store(store)
                .build();

        RunResult<Review> result = graph.run(new Review("x"));

        assertEquals(Limit.STEPS, assertInstanceOf(RunResult.LimitReached.class, result).limit());
        JsonNode record = Spec.record(graph, result.run());
        assertEquals(3, record.get("operations").size());
        assertEquals("steps", record.at("/run/limit/name").asText());
    }

    @Test
    void runsBranchesTogetherAndJoinsThemInOrder() throws Exception {
        CountDownLatch both = new CountDownLatch(2);
        Graph.Step<Review> meet = (review, context) -> {
            both.countDown();
            assertTrue(both.await(5, TimeUnit.SECONDS), "the branches run at the same time");
            return review;
        };
        List<Map<String, Review>> joined = new CopyOnWriteArrayList<>();
        Graph<Review> graph = Graph.builder("research", Review.class)
                .parallel("gather", (before, branches) -> {
                    joined.add(branches);
                    Review result = before;
                    for (Review branch : branches.values()) {
                        result = result.note(branch.notes().getLast());
                    }
                    return result;
                }, "web", "docs")
                .step("web", ToolEffect.READ_ONLY, meet)
                .step("webNote", ToolEffect.READ_ONLY, review -> review.note("web"))
                .step("docs", ToolEffect.READ_ONLY, meet)
                .step("docsNote", ToolEffect.READ_ONLY, review -> review.note("docs"))
                .step("write", ToolEffect.READ_ONLY, review -> review.withDraft("done"))
                .start("gather")
                .edge("web", "webNote")
                .edge("webNote", Graph.END)
                .edge("docs", "docsNote")
                .edge("docsNote", Graph.END)
                .edge("gather", "write")
                .edge("write", Graph.END)
                .store(store)
                .build();

        RunResult<Review> result = graph.run(new Review("x"));

        Review done = (Review) assertInstanceOf(RunResult.Completed.class, result).output();
        assertEquals(List.of("web", "docs"), done.notes());
        assertEquals(List.of("web", "docs"), List.copyOf(joined.getFirst().keySet()));
        JsonNode operations = Spec.record(graph, result.run()).get("operations");
        JsonNode write = operations.get(operations.size() - 1);
        assertEquals("1:write", write.path("path").asText());
        List<String> causes = new ArrayList<>();
        write.path("causedBy").forEach(cause -> causes.add(cause.asText()));
        List<String> branchEnds = new ArrayList<>();
        operations.forEach(operation -> {
            if (operation.path("path").asText().endsWith("/1:webNote")
                    || operation.path("path").asText().endsWith("/1:docsNote")) {
                branchEnds.add(operation.path("id").asText());
            }
        });
        assertEquals(2, causes.size());
        assertTrue(causes.containsAll(branchEnds), causes + " " + branchEnds);
        assertTrue(operations.toString().contains("0:gather/web/0:web"));
    }

    private GraphBuilder<Review> publishing(String... approval) {
        return Graph.builder("publishing", Review.class)
                .parallel("prepare", (before, branches) -> {
                    Review joined = before;
                    for (Review branch : branches.values()) {
                        for (String note : branch.notes()) {
                            joined = joined.note(note);
                        }
                    }
                    return joined;
                }, "publish", "index")
                .step("publish", ToolEffect.SIDE_EFFECT, review -> {
                    effects.add("publish " + review.topic());
                    return review.note("published");
                })
                .step("index", ToolEffect.READ_ONLY, review -> {
                    effects.add("index " + review.topic());
                    return review.note("indexed");
                })
                .start("prepare")
                .edge("publish", Graph.END)
                .edge("index", Graph.END)
                .edge("prepare", Graph.END)
                .requireApproval(approval)
                .store(store);
    }

    @Test
    void pausesOnceTheOtherBranchesHaveFinished() {
        Graph<Review> graph = publishing("publish").build();
        Events events = new Events();

        RunResult<Review> result = graph.run(new Review("x"), events);

        RunResult.AwaitingDecision<Review> waiting = paused(result);
        PendingDecision pending = waiting.pending().getFirst();
        assertEquals("publish", pending.toolName());
        assertEquals(PendingDecision.Reason.APPROVAL_REQUIRED, pending.reason());
        assertEquals(List.of("index x"), effects, "the other branch finished first");
        assertTrue(events.summary().contains("decide publish"));
        assertEquals("finished AWAITING_DECISION", events.summary().getLast());
        JsonNode record = Spec.record(graph, waiting.run());
        assertEquals("awaiting_decision", record.at("/run/status").asText());
        assertTrue(RunTimeline.render(graph.runRecord(waiting.run()))
                .contains("Waiting for a decision about"));

        // Another process can continue it, with a graph built the same way.
        RunResult<Review> done = publishing("publish").build()
                .resume(waiting.run(), List.of(pending.approve("ann")));

        Review review = (Review) assertInstanceOf(RunResult.Completed.class, done).output();
        assertEquals(List.of("published", "indexed"), review.notes());
        assertEquals(List.of("index x", "publish x"), effects, "finished steps don't run again");
        JsonNode publish = find(Spec.record(graph, waiting.run()), "publish");
        assertEquals("approved", publish.at("/decision/outcome").asText());
        assertEquals("succeeded", publish.path("status").asText());
    }

    @Test
    void skipsARejectedStep() {
        Graph<Review> graph = publishing("publish").build();
        RunResult.AwaitingDecision<Review> waiting = paused(graph.run(new Review("x")));

        RunResult<Review> done = graph.resume(waiting.run(),
                List.of(waiting.pending().getFirst().reject("ann", "not yet")));

        Review review = (Review) assertInstanceOf(RunResult.Completed.class, done).output();
        assertEquals(List.of("index x"), effects);
        assertEquals(List.of("indexed"), review.notes(), "it went on without publishing");
        JsonNode publish = find(Spec.record(graph, waiting.run()), "publish");
        assertEquals("rejected", publish.path("status").asText());
        assertEquals("not yet", publish.at("/decision/reason/value").asText());
    }

    @Test
    void runsAStepWithAReplacedStateOnlyIfItIsValid() {
        Graph<Review> graph = publishing("publish").build();
        RunResult.AwaitingDecision<Review> waiting = paused(graph.run(new Review("x")));
        PendingDecision pending = waiting.pending().getFirst();
        int entries = store.read(waiting.run()).size();

        assertThrows(IllegalArgumentException.class, () -> graph.resume(waiting.run(),
                List.of(pending.replaceArguments("ann", "{\"topic\":1}"))));
        assertEquals(entries, store.read(waiting.run()).size(), "nothing is written");

        graph.resume(waiting.run(), List.of(pending.replaceArguments("ann",
                "{\"topic\":\"y\",\"draft\":\"\",\"attempts\":0,\"notes\":[]}")));

        assertEquals(List.of("index x", "publish y"), effects);
        JsonNode publish = find(Spec.record(graph, waiting.run()), "publish");
        assertEquals("x", publish.at("/decision/originalInput/value/topic").asText());
        assertEquals("y", publish.at("/input/value/topic").asText());
    }

    @Test
    void passesDecisionsToTheAgentsItRuns() {
        Graph<Review> graph = Graph.builder("filing", Review.class)
                .agent("file", filer(), Review::prompt, Review::withDraft)
                .step("check", ToolEffect.READ_ONLY, review -> review.note("checked"))
                .start("file")
                .edge("file", "check")
                .edge("check", Graph.END)
                .store(store)
                .build();

        RunResult.AwaitingDecision<Review> waiting = paused(graph.run(new Review("x")));

        PendingDecision pending = waiting.pending().getFirst();
        assertEquals("save", pending.toolName());
        JsonNode file = find(Spec.record(graph, waiting.run()), "file");
        assertEquals("awaiting_decision", file.path("status").asText());
        assertEquals(waiting.pending(), paused(graph.resume(waiting.run())).pending());
        assertThrows(IllegalArgumentException.class, () -> graph.resume(waiting.run(),
                List.of(pending.replaceArguments("ann", "{\"name\":\"x\"}"))));

        RunResult<Review> done = graph.resume(waiting.run(), List.of(pending.approve("ann")));

        Review review = (Review) assertInstanceOf(RunResult.Completed.class, done).output();
        assertEquals("Filed", review.draft());
        assertEquals(List.of("save 1"), effects);
        RunId child = new RunId(find(Spec.record(graph, waiting.run()), "file")
                .path("childRunId").asText());
        JsonNode save = Spec.record(filer(), child).at("/operations/1");
        assertEquals("approved", save.at("/decision/outcome").asText());
        assertThrows(IllegalArgumentException.class, () -> filer().resume(child),
                "the graph resumes its agents' runs");
    }

    @Test
    void aGraphUsedAsAToolPausesItsCaller() {
        Graph<Review> graph = publishing("publish").build();
        ScriptedModel model = ScriptedModel.byTurn(toolCalls(toolCall("1", "publishing",
                        "{\"topic\":\"x\",\"draft\":\"\",\"attempts\":0,\"notes\":[]}")),
                text("Published"));
        Agent<String> agent = Agent.builder("main").model(model)
                .tools(graph.asTool("Publishes a review")).store(store).build();

        RunResult.AwaitingDecision<String> waiting = paused(agent.run("Publish it"));

        PendingDecision pending = waiting.pending().getFirst();
        assertEquals("publish", pending.toolName());
        assertEquals("publishing", pending.askedBy());
        assertEquals(List.of("index x"), effects);
        JsonNode call = Spec.record(agent, waiting.run()).at("/operations/1");
        assertEquals("awaiting_decision", call.path("status").asText());

        RunResult<String> done = agent.resume(waiting.run(), List.of(pending.approve("ana")));

        assertEquals("Published", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("index x", "publish x"), effects);
        String result = model.requests().getLast().messages().getLast().parts().getFirst()
                .toString();
        assertTrue(result.contains("published") && result.contains("indexed"), result);
    }

    @Test
    void anAgentCallsAGraphThatRunsAnAgentThatPauses() {
        Graph<Review> graph = Graph.builder("filing", Review.class)
                .agent("file", filer(), Review::prompt, Review::withDraft)
                .start("file")
                .edge("file", Graph.END)
                .store(store)
                .build();
        Agent<String> agent = Agent.builder("main")
                .model(ScriptedModel.byTurn(toolCalls(toolCall("1", "filing",
                        "{\"topic\":\"x\",\"draft\":\"\",\"attempts\":0,\"notes\":[]}")),
                        text("Done")))
                .tools(graph.asTool("Files a review")).store(store).build();

        RunResult.AwaitingDecision<String> waiting = paused(agent.run("File it"));
        PendingDecision pending = waiting.pending().getFirst();
        assertEquals("filer", pending.askedBy());

        assertThrows(IllegalArgumentException.class, () -> agent.resume(waiting.run(),
                List.of(pending.replaceArguments("ana", "{\"id\":1}"))));
        RunResult<String> done = agent.resume(waiting.run(), List.of(pending.approve("ana")));

        assertEquals("Done", assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("save 1"), effects);
    }

    private Agent<String> filer() {
        return Agent.builder("filer")
                .model(ScriptedModel.byTurn(toolCalls(toolCall("1", "save", "{\"id\":\"1\"}")),
                        text("Filed")))
                .tools(Tools.of("save", "Save it", Item.class, ToolEffect.SIDE_EFFECT,
                        (item, context) -> {
                            effects.add("save " + item.id());
                            return "saved";
                        }))
                .requireApproval("save")
                .store(store)
                .build();
    }

    @Test
    void failsIfARouteChoosesAnUndeclaredTarget() {
        Graph<Review> graph = Graph.builder("bad", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review)
                .step("write", ToolEffect.READ_ONLY, review -> review)
                .start("check")
                .route("check", review -> "nowhere", "write", Graph.END)
                .edge("write", Graph.END)
                .store(store)
                .build();

        AgentException e = assertThrows(AgentException.class, () -> graph.run(new Review("x")));

        assertTrue(e.getMessage().contains("nowhere"), e.getMessage());
        JsonNode record = Spec.record(graph, e.run());
        assertEquals("failed", record.at("/run/status").asText());
        assertEquals("failed", record.at("/operations/0/status").asText());
        assertThrows(AgentException.class, () -> graph.resume(e.run()), "it failed earlier");
    }

    @Test
    void failsIfAStepThrows() {
        Graph<Review> graph = Graph.builder("broken", Review.class)
                .step("check", ToolEffect.READ_ONLY, (review, context) -> {
                    throw new IllegalStateException("no network");
                })
                .start("check")
                .edge("check", Graph.END)
                .store(store)
                .build();

        AgentException e = assertThrows(AgentException.class, () -> graph.run(new Review("x")));

        assertEquals("Step check failed: no network", e.getMessage());
        assertEquals("Step check failed: no network",
                Spec.record(graph, e.run()).at("/operations/0/error/value").asText());
    }

    @Test
    void canBeUsedAsATool() {
        Graph<Review> graph = Graph.builder("checker", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review.note("checked"))
                .start("check")
                .edge("check", Graph.END)
                .store(store)
                .build();
        ScriptedModel model = ScriptedModel.of(toolCalls(toolCall("1", "checker",
                        "{\"topic\":\"x\",\"draft\":\"\",\"attempts\":0,\"notes\":[]}")),
                text("Checked"));
        Agent<String> agent = Agent.builder("main").model(model)
                .tools(graph.asTool("Checks a review")).store(store).build();

        RunResult<String> result = agent.run("Check it");

        assertEquals("Checked", assertInstanceOf(RunResult.Completed.class, result).output());
        String toolResult = model.requests().getLast().messages().getLast().parts().getFirst()
                .toString();
        assertTrue(toolResult.contains("checked"), toolResult);
        JsonNode call = Spec.record(agent, result.run()).at("/operations/1");
        assertEquals("read_only", call.path("effect").asText());
        JsonNode child = Spec.record(graph, new RunId(call.path("childRunId").asText()));
        assertEquals(result.run().value(), child.at("/run/parentRunId").asText());
        assertThrows(IllegalArgumentException.class,
                () -> graph.resume(new RunId(call.path("childRunId").asText())));
    }

    @Test
    void refusesToResumeAfterItChanged() {
        Graph<Review> graph = publishing("publish").build();
        RunResult.AwaitingDecision<Review> waiting = paused(graph.run(new Review("x")));
        Graph<Review> changed = publishing("publish", "index").build();
        List<Decision> approve =
                List.of(waiting.pending().getFirst().approve("ann"));

        assertThrows(ChangedAgentException.class, () -> changed.resume(waiting.run(), approve));

        RunResult<Review> done = changed.resume(
                waiting.run(), approve, RunOptions.defaults().allowingChangedAgent());
        assertInstanceOf(RunResult.Completed.class, done);
    }

    @Test
    void keepsAgentAndGraphRunsApart() {
        Graph<Review> graph = publishing().build();
        RunId graphRun = graph.run(new Review("x")).run();
        Agent<String> agent = writer(text("Hi"));
        RunId agentRun = Agent.builder("writer").model(ScriptedModel.of(text("Hi"))).store(store)
                .build().run("Hi").run();

        assertThrows(IllegalArgumentException.class, () -> Agent.builder("writer")
                .model(ScriptedModel.of()).store(store).build().resume(graphRun));
        assertThrows(IllegalArgumentException.class, () -> graph.resume(agentRun));
        assertThrows(IllegalArgumentException.class, () -> graph.resume(RunId.random()));
        assertEquals("writer", agent.name());
    }

    @Test
    void refusesGraphsThatCantRunAsDeclared() {
        assertInvalid("can never reach [orphan]", builder -> builder
                .step("orphan", ToolEffect.READ_ONLY, review -> review)
                .edge("orphan", Graph.END)
                .edge("check", Graph.END));
        assertInvalid("leads to nowhere", builder -> builder.route("check",
                review -> Graph.END, "nowhere", Graph.END));
        assertInvalid("has a loop", builder -> builder.route("check",
                review -> Graph.END, "check", Graph.END));
        assertInvalid("has no edge or route", builder -> { });
        assertInvalid("two nodes with one name", builder -> builder
                .step("check", ToolEffect.READ_ONLY, review -> review)
                .edge("check", Graph.END));
        assertInvalid("Approval is required for nope", builder -> builder
                .requireApproval("nope")
                .edge("check", Graph.END));
        assertInvalid("not allowed", builder -> builder
                .step("END", ToolEffect.READ_ONLY, review -> review)
                .edge("check", Graph.END));
        assertInvalid("at least two different branches", builder -> builder
                .parallel("both", (before, branches) -> before, "check")
                .start("both")
                .edge("both", Graph.END)
                .edge("check", Graph.END));
        assertThrows(IllegalArgumentException.class, () -> Graph.builder("g", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review)
                .edge("check", Graph.END)
                .edge("check", Graph.END));
        assertThrows(IllegalArgumentException.class, () -> Graph.builder("g", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review)
                .edge("check", Graph.END)
                .build(), "there is no start");
    }

    private static void assertInvalid(String problem, Consumer<GraphBuilder<Review>> change) {
        GraphBuilder<Review> builder = Graph.builder("g", Review.class)
                .step("check", ToolEffect.READ_ONLY, review -> review)
                .start("check");
        change.accept(builder);
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, builder::build);
        assertTrue(e.getMessage().contains(problem), e.getMessage());
    }

    @Test
    void drawsItsDefinitionAndARunOnTopOfIt() {
        Graph<Review> graph = review(writer(text("a weak draft"), text("a good draft")));

        JsonNode definition = Spec.check("graph", graph.toJson());
        assertEquals("write", definition.path("start").asText());
        assertEquals("agent", definition.at("/nodes/0/kind").asText());
        assertEquals("writer", definition.at("/nodes/0/agent").asText());
        assertEquals(3, definition.path("edges").size());
        String mermaid = graph.toMermaid();
        assertTrue(mermaid.startsWith("flowchart TD\n"), mermaid);
        assertTrue(mermaid.contains("n1([\"write<br>agent writer\"])"), mermaid);
        assertTrue(mermaid.contains("n2 -.-> finish"), mermaid);
        assertTrue(mermaid.contains("start --> n1"), mermaid);

        RunId run = graph.run(new Review("x")).run();
        String drawn = graph.toMermaid(graph.runRecord(run));
        assertTrue(drawn.contains("2× succeeded"), drawn);
        assertTrue(drawn.contains("class n1 done"), drawn);
        assertTrue(drawn.contains("linkStyle 0,1,2,3 "), drawn);

        Graph<Review> publishing = publishing("publish").build();
        RunId paused = publishing.run(new Review("x")).run();
        String waiting = publishing.toMermaid(publishing.runRecord(paused));
        assertTrue(waiting.contains("class n2 waiting"), waiting);
        assertTrue(waiting.contains("class n3 done"), waiting);
        assertTrue(waiting.contains("n1 ==> n2"), waiting);
    }

    private static <S> RunResult.AwaitingDecision<S> paused(RunResult<S> result) {
        @SuppressWarnings("unchecked")
        RunResult.AwaitingDecision<S> waiting =
                assertInstanceOf(RunResult.AwaitingDecision.class, result);
        return waiting;
    }

    private static JsonNode find(JsonNode record, String node) {
        JsonNode found = null;
        for (JsonNode operation : record.get("operations")) {
            if (operation.path("node").asText().equals(node)) {
                found = operation;
            }
        }
        return found;
    }
}
