// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.GraphBuilder;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.Price;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.schema.Description;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/**
 * Runs in every state that one version can leave to another, and the agents and graphs that made
 * them. The ID of each run is the name of its scenario.
 *
 * <p>{@code compat/run-rolling.sh} also compiles this class and {@link StoredRunsFromV011Test}
 * against the 0.1.1 release, so they may use only what 0.1.1 has.
 */
final class StoredRuns {

    record Item(String id) {}

    record Found(@Description("What was found") String summary) {}

    record Order(String item, List<String> notes) {

        Order note(String note) {
            List<String> all = new ArrayList<>(notes);
            all.add(note);
            return new Order(item, all);
        }
    }

    /** Thrown where a real process would have ended. */
    static final class Stop extends Error {

        private static final long serialVersionUID = 1L;

        Stop() {
            super("Stopped on purpose", null, false, false);
        }
    }

    /** Each runs up to the point where the other version takes over. */
    static final Map<String, BiConsumer<StoredRuns, RunOptions>> SCENARIOS = new LinkedHashMap<>();

    static {
        SCENARIOS.put("completed", (runs, options) ->
                runs.reader(lookupThenAnswer()).run("Find item 1", options));
        SCENARIOS.put("completed-with-cost", (runs, options) ->
                runs.pricedReader().run("Find item 1", options));
        SCENARIOS.put("stopped-at-a-limit", (runs, options) ->
                runs.limitedReader().run("Find item 1", options));
        SCENARIOS.put("paused", (runs, options) -> runs.filer().run("File item 7", options));
        SCENARIOS.put("resumed-then-stopped-in-model-call", (runs, options) -> {
            RunResult<String> paused = runs.filer().run("File item 7", options);
            runs.stopAfter("model_attempt_started");
            runs.stopping(() -> runs.filer().resume(paused.run(), approveAll(paused)));
        });
        SCENARIOS.put("stopped-in-tool", (runs, options) -> {
            runs.stopAfter("tool_started");
            runs.stopping(() -> runs.writer().run("Note item 3", options));
        });
        SCENARIOS.put("stopped-in-model-call", (runs, options) -> {
            runs.stopAfter("tool_finished", "model_attempt_started");
            runs.stopping(() -> runs.reader(lookupThenAnswer()).run("Find item 1", options));
        });
        SCENARIOS.put("nested", (runs, options) ->
                runs.manager(runs.reader(lookupThenAnswer())).run("Find item 1", options));
        SCENARIOS.put("nested-paused", (runs, options) ->
                runs.manager(runs.filer()).run("File item 7", options));
        SCENARIOS.put("nested-stopped-in-model-call", (runs, options) -> {
            runs.stopAfter("agent_called", "model_attempt_started");
            runs.stopping(() ->
                    runs.manager(runs.reader(lookupThenAnswer())).run("Find item 1", options));
        });
        SCENARIOS.put("graph", (runs, options) ->
                runs.allOrders().run(new Order("tea", List.of()), options));
        SCENARIOS.put("graph-paused", (runs, options) ->
                runs.approvedOrders().run(new Order("tea", List.of()), options));
        SCENARIOS.put("graph-paused-in-agent", (runs, options) ->
                runs.filing().run(new Order("7", List.of()), options));
        SCENARIOS.put("graph-stopped-in-step", (runs, options) -> {
            runs.stopAfter("step_started", "step_started", "step_started");
            runs.stopping(() ->
                    runs.allOrders().run(new Order("tea", List.of()), options));
        });
        SCENARIOS.put("graph-paused-in-branch", (runs, options) ->
                runs.branches().run(new Order("tea", List.of()), options));
        SCENARIOS.put("graph-as-tool-paused", (runs, options) ->
                runs.clerk().run("Order tea", options));
    }

    static List<String> names() {
        return List.copyOf(SCENARIOS.keySet());
    }

    /** What the tools and steps did, in order. */
    final List<String> effects = new CopyOnWriteArrayList<>();
    final RunStore store;
    private final List<String> stopAfter = new ArrayList<>();
    private boolean stopped;

    StoredRuns(RunStore inner) {
        this.store = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                synchronized (stopAfter) {
                    if (stopped) {
                        throw new Stop();
                    }
                    inner.append(run, expectedSequence, entries);
                    for (JournalEntry entry : entries) {
                        if (!stopAfter.isEmpty() && entry.type().equals(stopAfter.getFirst())) {
                            stopAfter.removeFirst();
                            stopped = stopAfter.isEmpty();
                        }
                    }
                    if (stopped) {
                        throw new Stop();
                    }
                }
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return inner.read(run);
            }
        };
    }

    /** Runs a scenario in a new store, and returns its journals in the order they were started. */
    static Map<RunId, List<JournalEntry>> journals(
            String scenario, BiConsumer<StoredRuns, RunOptions> start) {
        InMemoryRunStore inner = new InMemoryRunStore();
        List<RunId> ids = new ArrayList<>();
        StoredRuns runs = new StoredRuns(new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                inner.append(run, expectedSequence, entries);
                if (expectedSequence == 0) {
                    ids.add(run);
                }
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return inner.read(run);
            }
        });
        start.accept(runs, RunOptions.defaults().withRunId(new RunId(scenario)));
        Map<RunId, List<JournalEntry>> journals = new LinkedHashMap<>();
        ids.forEach(id -> journals.put(id, inner.read(id)));
        return journals;
    }

    static List<Decision> approveAll(RunResult<?> result) {
        if (result instanceof RunResult.AwaitingDecision<?> waiting) {
            return waiting.pending().stream().map(pending -> pending.approve("ana")).toList();
        }
        throw new AssertionError("Not paused: " + result);
    }

    /** Stops the process, as it were, once entries of these types have been saved in turn. */
    private void stopAfter(String... types) {
        stopAfter.addAll(List.of(types));
    }

    private void stopping(Runnable run) {
        try {
            run.run();
        } catch (Stop e) {
            return;
        }
        throw new AssertionError("Not stopped: " + stopAfter);
    }

    static ScriptedModel lookupThenAnswer() {
        return ScriptedModel.byTurn(
                toolCalls(toolCall("c1", "lookup", "{\"id\":\"1\"}")), text("Found ", "it"));
    }

    Agent<String> reader(ChatModel model) {
        return readerWith(model).build();
    }

    AgentBuilder<String> readerWith(ChatModel model) {
        return Agent.builder("reader").instructions("Look things up.").model(model)
                .tools(lookup()).store(store);
    }

    /** Uses typed output, reasoning, prices and a fallback. */
    Agent<Found> pricedReader() {
        ChatModel down = ScriptedModel.of(failure(true), failure(true))
                .withName("test", "down");
        ChatModel up = ScriptedModel.byTurn(
                ScriptedReply.message(StopReason.TOOL_CALLS,
                        new Part.Reasoning("I should look", new ProviderData("test", "{\"s\":1}")),
                        toolCall("c1", "lookup", "{\"id\":\"1\"}")),
                text("{\"summary\":\"It\"}"));
        return readerWith(FallbackModel.of(down, up)).output(Found.class)
                .prices(Prices.builder("USD")
                        .price("test", "down", Price.perMillionTokens("1", "2"))
                        .price("test", "scripted", Price.perMillionTokens("3", "15"))
                        .build())
                .build();
    }

    Agent<String> limitedReader() {
        return readerWith(lookupThenAnswer())
                .limits(Limits.defaults().withMaxModelCalls(1)).build();
    }

    Agent<String> filer() {
        return filerWith(saveThenAnswer()).build();
    }

    static ScriptedModel saveThenAnswer() {
        return ScriptedModel.byTurn(
                toolCalls(toolCall("c1", "save", "{\"id\":\"7\"}")), text("Filed"));
    }

    AgentBuilder<String> filerWith(ChatModel model) {
        return Agent.builder("filer").instructions("File what you are given.").model(model)
                .tools(save("save")).requireApproval("save").store(store);
    }

    Agent<String> writer() {
        return Agent.builder("writer").instructions("Write notes.")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("c1", "save_note", "{\"id\":\"3\"}")), text("Saved")))
                .tools(save("save_note")).store(store).build();
    }

    Agent<String> manager(Agent<String> helper) {
        return Agent.builder("manager").instructions("Delegate.")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("m1", helper.name(), "{\"input\":\"Do it\"}")),
                        text("Done")))
                .tools(helper.asTool("Helps")).store(store).build();
    }

    /** An agent, a read-only step and a side effect. */
    GraphBuilder<Order> orders() {
        Agent<String> drafter = Agent.builder("drafter").model(ScriptedModel.byTurn(text("Two")))
                .store(store).build();
        return Graph.builder("orders", Order.class)
                .agent("draft", drafter, order -> "Draft an order for " + order.item(), Order::note)
                .step("check", ToolEffect.READ_ONLY, order -> order.note("checked"))
                .step("send", ToolEffect.SIDE_EFFECT, order -> {
                    effects.add("sent " + order.item());
                    return order.note("sent");
                })
                .start("draft")
                .edge("draft", "check")
                .route("check", order -> order.item().isEmpty() ? Graph.END : "send",
                        "send", Graph.END)
                .edge("send", Graph.END)
                .store(store);
    }

    Graph<Order> allOrders() {
        return orders().build();
    }

    Graph<Order> approvedOrders() {
        return orders().requireApproval("send").build();
    }

    /** Its only step is an agent that needs approval. */
    Graph<Order> filing() {
        return Graph.builder("filing", Order.class)
                .agent("file", filer(), order -> "File item " + order.item(), Order::note)
                .start("file").edge("file", Graph.END).store(store).build();
    }

    Graph<Order> branches() {
        return branching().build();
    }

    GraphBuilder<Order> branching() {
        return Graph.builder("branches", Order.class)
                .parallel("prepare", (before, branches) -> {
                    Order joined = before;
                    for (Order branch : branches.values()) {
                        joined = joined.note(branch.notes().getLast());
                    }
                    return joined;
                }, "publish", "index")
                .step("publish", ToolEffect.SIDE_EFFECT, order -> {
                    effects.add("published " + order.item());
                    return order.note("published");
                })
                .step("index", ToolEffect.READ_ONLY, order -> order.note("indexed"))
                .start("prepare")
                .edge("publish", Graph.END).edge("index", Graph.END).edge("prepare", Graph.END)
                .requireApproval("publish").store(store);
    }

    /** Calls a graph that needs approval. */
    Agent<String> clerk() {
        return Agent.builder("clerk").instructions("Order things.")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("g1", "orders", "{\"item\":\"tea\",\"notes\":[]}")),
                        text("Ordered")))
                .tools(approvedOrders().asTool("Orders an item")).store(store).build();
    }

    private static Tool lookup() {
        return Tools.of("lookup", "Looks an item up", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> "item " + item.id());
    }

    private Tool save(String name) {
        return Tools.of(name, "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                (item, context) -> {
                    effects.add("saved " + item.id());
                    return "saved " + item.id();
                });
    }
}
