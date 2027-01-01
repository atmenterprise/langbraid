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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.content.MissingContentException;
import uk.appsthatmatter.langbraid.core.content.ChangedContentException;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.record.Redaction;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** The context budget, and tool results that are too large to send in full. */
@Timeout(20)
class ContextTest {

    record Item(String id) {}

    record Answer(int number) {}

    private static final Pattern SAVED_ID = Pattern.compile("saved with id ([0-9a-f]{32})");
    private static final int FIVE_MB = 5 * 1024 * 1024;
    private static final ScriptedReply LOOK_UP =
            toolCalls(toolCall("1", "lookup", "{\"id\":\"1\"}"));

    private final RunStore store = new InMemoryRunStore();
    private final ContentStore contents = new InMemoryContentStore();

    // Large results

    @Test
    void sendsOnlyAPreviewOfALargeResultAndKeepsTheRestOutOfTheJournal() {
        String large = digits(FIVE_MB);
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP,
                readResult("2", ",\"offset\":5242000,\"length\":100"),
                readResult("3", ",\"length\":5000000"), text("Done"));
        Agent<String> agent = saving(model, lookup(large)).build();

        RunResult<String> result = completed(agent.run("Go"));

        for (ChatRequest request : model.requests()) {
            assertTrue(request.estimatedInputTokens() < 6000, "sent "
                    + request.estimatedInputTokens());
        }
        for (JournalEntry entry : store.read(result.run())) {
            assertTrue(entry.dataJson().length() < 40_000,
                    entry.type() + " has " + entry.dataJson().length());
        }
        String preview = lastResult(model.requests().get(1));
        assertTrue(preview.endsWith(large.substring(0, 2048)), preview);
        assertTrue(preview.contains("5242880 bytes"), preview);
        assertEquals("Bytes 5242000 to 5242100 of 5242880. Continue from offset 5242100.\n\n"
                + large.substring(5_242_000, 5_242_100), lastResult(model.requests().get(2)));
        // No more than the largest result that is sent in full, which is never saved again.
        assertEquals("Bytes 0 to 16384 of 5242880. Continue from offset 16384.\n\n"
                + large.substring(0, 16_384), lastResult(model.requests().get(3)));

        JsonNode record = Spec.record(agent, result.run());
        JsonNode lookup = operations(record, "tool_call").getFirst();
        ContentRef ref = new ContentRef(lookup.at("/resultContent/id").asText(),
                lookup.at("/resultContent/size").asLong(),
                lookup.at("/resultContent/sha256").asText());
        assertEquals(large, contents.read(result.run(), ref));
        JsonNode shortened =
                operations(record, "model_call").get(1).at("/request/context/shortened/0");
        assertEquals("lookup", shortened.path("tool").asText());
        assertEquals(FIVE_MB, shortened.path("size").asInt());
        assertEquals(preview.length(), shortened.path("sentSize").asInt());
        assertEquals(ref.id(), shortened.path("contentId").asText());
        String timeline = RunTimeline.render(agent.runRecord(result.run()));
        assertTrue(timeline.contains("saved      5242880 bytes as " + ref.id()), timeline);
        assertTrue(timeline.contains("shortened  lookup from 5242880 to "), timeline);
    }

    @Test
    void sendsASmallResultInFull() {
        ScriptedModel model = ScriptedModel.of(LOOK_UP, text("Done"));
        Agent<String> agent = saving(model, lookup(digits(16 * 1024))).build();
        RunId run = agent.run("Go").run();
        assertEquals(digits(16 * 1024), lastResult(model.requests().get(1)));
        assertFalse(Spec.record(agent, run).toString().contains("resultContent"));
    }

    @Test
    void neverSplitsACharacterInAPreview() {
        ScriptedModel model = ScriptedModel.byTurn(
                LOOK_UP, readResult("2", ",\"offset\":1024,\"length\":8"), text("Done"));
        saving(model, lookup("x" + "\uD83D\uDE00".repeat(5000)))
                .contextPolicy(ContextPolicy.defaults().withResultSize(4096, 1024)).build()
                .run("Go");
        String preview = lastResult(model.requests().get(1));
        assertTrue(preview.contains("The first 1021 follow"), preview);
        assertTrue(preview.endsWith("x" + "\uD83D\uDE00".repeat(255)), preview);
        assertTrue(lastResult(model.requests().get(2)).startsWith("Bytes 1025 to 1033 of 20001."));
    }

    @Test
    void explainsWhatIsWrongWithARequestToRead() {
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP,
                toolCalls(toolCall("2", "read_result", "{\"id\":\"../../etc/passwd\"}")),
                readResult("3", ",\"offset\":-1"),
                readResult("4", ",\"offset\":20000"),
                readResult("5", ",\"length\":0"),
                readResult("6", ",\"offset\":99999999999999999999"),
                text("Done"));
        completed(saving(model, lookup(digits(20_000))).build().run("Go"));
        List<String> errors = model.requests().stream().skip(2).map(ContextTest::lastResult)
                .toList();
        assertEquals(List.of(
                "Invalid arguments: id is not the id of a result saved in this conversation",
                "Invalid arguments: offset must be from 0 to 19999, because the result has 20000"
                        + " bytes",
                "Invalid arguments: offset must be from 0 to 19999, because the result has 20000"
                        + " bytes",
                "Invalid arguments: length must be at least 1",
                "Invalid arguments: offset is out of range"), errors);
    }

    @Test
    void savesLargeErrorsAndWhatInterceptorsAndNestedAgentsReturn() {
        Agent<String> worker = Agent.builder("worker").model(ScriptedModel.of(
                text(digits(30_000)))).build();
        Tool broken = Tools.of("broken", "Fails", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> {
                    throw new IllegalStateException(digits(25_000));
                });
        ScriptedModel model = ScriptedModel.of(toolCalls(
                toolCall("1", "broken", "{\"id\":\"1\"}"),
                toolCall("2", "worker", "{\"input\":\"Go\"}"),
                toolCall("3", "lookup", "{\"id\":\"1\"}")), text("Done"));
        Agent<String> agent = saving(model, lookup("short"))
                .tools(broken, worker.asTool("Works"))
                .interceptTools((call, context, next) -> {
                    ToolOutput output = next.proceed(call);
                    return call.name().equals("lookup")
                            ? ToolOutput.of(digits(20_000)) : output;
                }).build();

        RunId run = completed(agent.run("Go")).run();

        List<Part> results = model.requests().get(1).messages().getLast().parts();
        assertTrue(results.stream().allMatch(part ->
                SAVED_ID.matcher(((Part.ToolResult) part).content()).find()), results::toString);
        assertTrue(((Part.ToolResult) results.getFirst()).error());
        List<Integer> sizes = operations(Spec.record(agent, run), "tool_call").stream()
                .map(call -> call.at("/resultContent/size").asInt()).toList();
        assertEquals(List.of(25_000 + "broken failed: ".length(), 30_000, 20_000), sizes);
    }

    @Test
    void savesACachedResultForEachRun() {
        AtomicInteger calls = new AtomicInteger();
        Tool lookup = Tools.of("lookup", "Looks up", Item.class, ToolEffect.READ_ONLY,
                (item, context) -> {
                    calls.incrementAndGet();
                    return digits(20_000);
                });
        Agent<String> agent = saving(ScriptedModel.byTurn(
                LOOK_UP, readResult("2", ",\"offset\":19990"), text("Done")), lookup)
                .toolPolicy("lookup", ToolPolicy.none().withCache(5, Duration.ofMinutes(1)))
                .build();
        RunOptions options = RunOptions.defaults().withUser("ann").withTenant("acme");
        RunId first = completed(agent.run("Go", options)).run();
        RunId second = completed(agent.run("Go", options)).run();
        assertEquals(1, calls.get());
        contents.delete(first);
        JsonNode read = operations(Spec.record(agent, second), "tool_call").get(1);
        assertEquals("succeeded", read.path("status").asText(), read::toString);
        assertEquals(1, operations(Spec.record(agent, second), "tool_call").stream()
                .filter(call -> call.has("resultContent")).count());
    }

    @Test
    void worksWithATypedAnswer() {
        Agent<Answer> agent = saving(ScriptedModel.byTurn(
                LOOK_UP, toolCalls(toolCall("2", "submit_answer", "{\"number\":7}")))
                .withCapabilities(ModelInfo.Capability.TOOLS), lookup(digits(20_000)))
                .output(Answer.class).build();
        assertEquals(new Answer(7), agent.call("Go"));
    }

    @Test
    void goesOnWithTheStartIfAResultCannotBeSaved() {
        ScriptedModel model = ScriptedModel.of(LOOK_UP, text("Done"));
        Agent<String> agent = agent(model, lookup(digits(20_000)))
                .contentStore(new InMemoryContentStore(1000)).build();
        RunId run = completed(agent.run("Go")).run();
        String sent = lastResult(model.requests().get(1));
        assertTrue(sent.contains("Only the first 2048 of 20000 bytes follow"), sent);
        assertEquals("succeeded",
                operations(Spec.record(agent, run), "tool_call").getFirst().path("status").asText());
    }

    @Test
    void refusesAnotherToolNamedReadResult() {
        Tool other = tool("read_result", "x");
        ScriptedModel model = ScriptedModel.of(text("Done"));
        IllegalArgumentException atBuild = assertThrows(IllegalArgumentException.class,
                () -> saving(model, other).build());
        assertTrue(atBuild.getMessage().contains("has its own tool named read_result"));
        Agent<String> provided = saving(model, lookup("x"))
                .toolProvider(run -> List.of(other)).build();
        Exception atRun = assertThrows(RuntimeException.class, () -> provided.run("Go"));
        assertTrue(atRun.getMessage().contains("has its own tool named read_result"),
                atRun::toString);
        assertThrows(IllegalArgumentException.class, () -> saving(model, lookup("x"))
                .toolPolicy("read_result", ToolPolicy.none().withCache(1, Duration.ofHours(1)))
                .build());
        // Without a content store the name is free.
        agent(model, other).build();
    }

    // Who can read what

    @Test
    void readsTheResultsOfEarlierTurnsOfTheSameConversationOnly() {
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP, text("First"),
                readResult("2", ",\"offset\":19990"), text("Second"),
                readResult("3", ",\"offset\":19990"), text("Third"));
        Agent<String> agent = saving(model, lookup(digits(20_000))).build();
        RunOptions turn = RunOptions.defaults().withUser("ann")
                .withConversation(ConversationId.random());
        RunId first = agent.run("One", turn).run();
        agent.run("Two", turn);
        assertTrue(lastResult(model.requests().get(3)).startsWith("Bytes 19990 to 20000 of"),
                lastResult(model.requests().get(3)));

        String id = savedId(model.requests().get(1));
        ScriptedModel stranger = ScriptedModel.of(
                toolCalls(toolCall("9", "read_result", "{\"id\":\"" + id + "\"}")), text("No"));
        saving(stranger, lookup("x")).build().run("Go",
                RunOptions.defaults().withUser("ann").withConversation(ConversationId.random()));
        assertTrue(lastResult(stranger.requests().get(1)).contains("is not the id"));

        contents.delete(first);
        completed(agent.run("Three", turn));
        String missing = lastResult(model.requests().get(5));
        assertTrue(missing.startsWith("read_result failed: Content " + id), missing);
    }

    @Test
    void redactsEveryPartOfAResultThatIsRedacted() {
        ScriptedModel model = ScriptedModel.byTurn(
                LOOK_UP, readResult("2", ",\"offset\":4000,\"length\":50"), text("Done"),
                readResult("3", ",\"offset\":5000,\"length\":50"), text("Done"));
        Agent<String> agent = saving(model, lookup("secret".repeat(5000)))
                .interceptModel((request, context, next) -> next.proceed(new ChatRequest(
                        request.instructions() + "!", request.messages(), request.tools(),
                        request.outputSchemaJson(), request.maxOutputTokens())))
                .build();
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        Redaction hideLookup = (field, tool) ->
                field == Redaction.Field.TOOL_RESULT && "lookup".equals(tool)
                        ? Optional.of("private") : Optional.empty();
        for (String input : List.of("One", "Two")) {
            RunId run = completed(agent.run(input, turn)).run();
            assertTrue(agent.runRecord(run).toJson().contains("secret"));
            String json = new RunRecordExporter(store).export(run, hideLookup).toJson();
            Spec.check("run-record", json);
            assertFalse(json.contains("secret"), json);
            assertFalse(json.contains("sha256\":"), json);
            assertFalse(json.contains("contentId"), json);
            // The ID is part of the hash, so it could confirm a guess.
            assertFalse(json.contains(savedId(model.requests().get(1))), json);
            assertTrue(json.contains("\"reason\":\"private\""), json);
        }
    }

    // Resuming

    @Test
    void refusesToResumeIfSavedContentIsMissingOrChanged() {
        Tampered tampered = new Tampered(contents);
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP,
                toolCalls(toolCall("2", "send", "{\"id\":\"1\"}")), text("Done"));
        Agent<String> agent = agent(model, lookup(digits(20_000)), tool("send", "sent"))
                .requireApproval("send").contentStore(tampered).build();
        RunResult.AwaitingDecision<String> paused =
                (RunResult.AwaitingDecision<String>) agent.run("Go");
        var approval = List.of(paused.pending().getFirst().approve("ann"));
        int before = store.read(paused.run()).size();

        tampered.missing = true;
        assertThrows(MissingContentException.class, () -> agent.resume(paused.run(), approval));
        tampered.missing = false;
        tampered.changed = true;
        assertThrows(ChangedContentException.class, () -> agent.resume(paused.run(), approval));
        assertEquals(before, store.read(paused.run()).size(), "nothing was written");

        tampered.changed = false;
        completed(agent.resume(paused.run(), approval));
    }

    @Test
    void checksTheContentOfNestedRunsBeforeResumingAnything() {
        Tampered tampered = new Tampered(contents);
        Agent<String> worker = agent(ScriptedModel.byTurn(LOOK_UP,
                        toolCalls(toolCall("2", "send", "{\"id\":\"1\"}")), text("Worked")),
                lookup(digits(20_000)), tool("send", "sent"))
                .requireApproval("send").contentStore(tampered).build();
        Graph<Item> graph = Graph.builder("graph", Item.class)
                .agent("work", worker, Item::id, (item, answer) -> item)
                .start("work").edge("work", Graph.END).store(store).build();
        Agent<String> outer = agent(ScriptedModel.byTurn(
                toolCalls(toolCall("1", "graph", "{\"id\":\"1\"}")), text("Done")),
                graph.asTool("Works")).build();
        RunResult.AwaitingDecision<String> paused =
                (RunResult.AwaitingDecision<String>) outer.run("Go");
        var approval = List.of(paused.pending().getFirst().approve("ann"));
        int before = store.read(paused.run()).size();

        tampered.missing = true;
        assertThrows(MissingContentException.class, () -> outer.resume(paused.run(), approval));
        assertEquals(before, store.read(paused.run()).size(), "nothing was written");

        tampered.missing = false;
        assertEquals("Done", completed(outer.resume(paused.run(), approval)).output());
    }

    // The budget

    @Test
    void recordsTheSectionsOfEveryCallIfTheWindowIsKnown() {
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP, text("Done"), LOOK_UP, text("Done"))
                .withContextWindow(100_000);
        Agent<String> agent = agent(model, lookup("found")).instructions("Be brief").build();
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        agent.run("One", turn);
        RunId run = completed(agent.run("Two", turn)).run();

        JsonNode record = Spec.record(agent, run);
        List<List<String>> names = new ArrayList<>();
        for (JsonNode call : operations(record, "model_call")) {
            JsonNode context = call.at("/request/context");
            // The window, less 16,000 tokens for the answer and a tenth for safety.
            assertEquals(74_000, context.path("budget").asLong());
            assertFalse(context.path("counted").asBoolean());
            long sum = 0;
            List<String> sections = new ArrayList<>();
            for (JsonNode section : context.path("sections")) {
                sections.add(section.path("name").asText());
                sum += section.path("tokens").asLong();
            }
            assertEquals(context.path("tokens").asLong(), sum);
            names.add(sections);
        }
        assertEquals(List.of(
                List.of("instructions", "tools", "earlier_turns", "input"),
                List.of("instructions", "tools", "earlier_turns", "input", "messages",
                        "tool_results")), names);
        String timeline = RunTimeline.render(agent.runRecord(run));
        assertTrue(timeline.contains(" of 74000 tokens, estimated: instructions 2, "), timeline);
    }

    @Test
    void savesTheContextTogetherWithTheCall() {
        List<String> appends = new ArrayList<>();
        RunStore watched = new RunStore() {
            @Override
            public void append(RunId run, long expected, List<JournalEntry> entries) {
                store.append(run, expected, entries);
                appends.add(String.join(" ", entries.stream().map(JournalEntry::type).toList()));
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };
        agent(ScriptedModel.byTurn(LOOK_UP, text("Done")).withContextWindow(100_000),
                lookup("found")).store(watched).build().run("Go");
        assertEquals(List.of("run_started", "model_call_started context_assembled",
                "model_attempt_started", "model_call_finished", "tool_requested", "tool_started",
                "tool_finished", "message_added model_call_started context_assembled",
                "model_attempt_started", "model_call_finished", "run_finished"), appends);
    }

    @Test
    void changesNothingWithoutAWindowOrWithAnUnlimitedPolicy() {
        for (boolean unlimited : List.of(false, true)) {
            ScriptedModel model = ScriptedModel.byTurn(LOOK_UP, text("Done"));
            AgentBuilder<String> builder = agent(
                    unlimited ? model.withContextWindow(10) : model, lookup(digits(100_000)));
            if (unlimited) {
                builder.contextPolicy(ContextPolicy.unlimited());
            }
            Agent<String> agent = builder.build();
            RunId run = completed(agent.run("Go")).run();
            assertFalse(types(run).contains("context_assembled"));
            assertFalse(Spec.record(agent, run).toString().contains("\"context\""));
        }
    }

    @Test
    void stopsIfTheInstructionsAndInputAloneAreTooMuch() {
        ScriptedModel model = ScriptedModel.of(text("never"));
        Agent<String> agent = Agent.builder("agent").model(model).store(store)
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(100)).build();
        RunResult.LimitReached<?> stopped = assertInstanceOf(
                RunResult.LimitReached.class, agent.run("x".repeat(1000)));
        assertEquals(Limit.CONTEXT, stopped.limit());
        assertEquals(List.of(), model.requests());
        assertEquals(List.of("run_started", "context_assembled", "run_finished"),
                types(stopped.run()));
        JsonNode record = Spec.record(agent, stopped.run());
        assertEquals("{\"name\":\"context\",\"allowed\":100,\"used\":250}",
                record.at("/run/limit").toString());
        assertEquals("[{\"name\":\"input\",\"tokens\":250}]",
                record.at("/run/context/sections").toString());
        assertEquals(stopped, agent.resume(stopped.run()));
    }

    @Test
    void stopsWhenTheHistoryNoLongerFits() {
        // Without a report from the model, only the estimate counts.
        ScriptedReply again = LOOK_UP.withUsage(new Usage(0, 5));
        ScriptedModel model = ScriptedModel.of(again, again, again, again, again, again);
        Agent<String> agent = agent(model, lookup("x".repeat(400)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(400)).build();
        RunResult.LimitReached<?> stopped =
                assertInstanceOf(RunResult.LimitReached.class, agent.run("Go"));
        assertEquals(Limit.CONTEXT, stopped.limit());
        assertEquals(4, model.requests().size());
        // What was sent before never changed.
        for (int i = 1; i < 4; i++) {
            List<Message> before = model.requests().get(i - 1).messages();
            assertEquals(before, model.requests().get(i).messages().subList(0, before.size()));
        }
    }

    @Test
    void correctsTheEstimateWithWhatTheModelReported() {
        ScriptedReply heavy = LOOK_UP.withUsage(new Usage(900, 5));
        ScriptedModel model = ScriptedModel.byTurn(heavy, text("Done"));
        Agent<String> agent = agent(model, lookup("x".repeat(400)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1000)).build();
        RunResult.LimitReached<?> stopped =
                assertInstanceOf(RunResult.LimitReached.class, agent.run("Go"));
        long used = Spec.record(agent, stopped.run()).at("/run/limit/used").asLong();
        assertTrue(used > 1000 && used < 1100, "used " + used);
    }

    @Test
    void asksTheProviderToCountOnlyNearTheBudget() {
        Counting far = new Counting(ScriptedModel.of(text("Done")), OptionalLong.of(5));
        budget(far, 1000).run("x".repeat(3000));
        assertEquals(0, far.counts.get());

        // The estimate of 1,100 is too much, but the provider counts less.
        Counting near = new Counting(ScriptedModel.of(text("Done")), OptionalLong.of(900));
        Agent<String> agent = budget(near, 1000);
        RunId run = completed(agent.run("x".repeat(4400))).run();
        assertEquals(1, near.counts.get());
        JsonNode context = operations(Spec.record(agent, run), "model_call").getFirst()
                .at("/request/context");
        assertEquals(900, context.path("tokens").asInt());
        assertTrue(context.path("counted").asBoolean());

        Counting more = new Counting(ScriptedModel.of(text("Done")), OptionalLong.of(1001));
        assertInstanceOf(RunResult.LimitReached.class,
                budget(more, 1000).run("x".repeat(3600)));
    }

    @Test
    void usesTheEstimateIfCountingFailsOrCouldSendTooMuch() {
        Counting failing = new Counting(ScriptedModel.of(text("Done")), null);
        completed(budget(failing, 1000).run("x".repeat(3600)));
        assertEquals(1, failing.counts.get());

        // An interceptor may remove what the provider must not see.
        Counting intercepted = new Counting(ScriptedModel.of(text("Done")), OptionalLong.of(5));
        completed(Agent.builder("agent").model(intercepted)
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1000))
                .interceptModel((request, context, next) -> next.proceed(request))
                .build().run("x".repeat(3600)));
        assertEquals(0, intercepted.counts.get());
    }

    @Test
    void shortensResultsThatDoNotFitWithoutAContentStore() {
        ScriptedModel model = ScriptedModel.byTurn(toolCalls(
                toolCall("1", "lookup", "{\"id\":\"1\"}"),
                toolCall("2", "small", "{\"id\":\"1\"}"),
                toolCall("3", "lookup", "{\"id\":\"2\"}")), text("Done"))
                .withContextWindow(20_000);
        Agent<String> agent = agent(model, lookup(digits(FIVE_MB)), tool("small", "s")).build();
        RunId run = completed(agent.run("Go")).run();

        ChatRequest sent = model.requests().get(1);
        // 20,000 less a quarter and a tenth.
        assertTrue(sent.estimatedInputTokens() <= 13_000);
        assertTrue(sent.estimatedInputTokens() > 11_000);
        List<String> results = sent.messages().getLast().parts().stream()
                .map(part -> ((Part.ToolResult) part).content()).toList();
        assertTrue(results.getFirst().startsWith("This result of lookup is too large"));
        assertEquals("s", results.get(1));
        assertEquals(results.getFirst(), results.get(2));

        JsonNode record = Spec.record(agent, run);
        JsonNode shortened =
                operations(record, "model_call").get(1).at("/request/context/shortened");
        assertEquals(2, shortened.size());
        assertEquals(results.getFirst().length(), shortened.at("/0/sentSize").asInt());
        assertFalse(shortened.at("/0").has("contentId"));
        // Nothing is lost: the call's own entry has all of it, once.
        assertEquals(FIVE_MB, operations(record, "tool_call").getFirst()
                .at("/result/value").asText().length());
    }

    @Test
    void keepsAsMuchAsFitsOfAResultWithManyTokens() {
        // Two tokens for each one that is estimated.
        ScriptedModel script = ScriptedModel.byTurn(LOOK_UP, text("Done"));
        ChatModel dense = new ChatModel() {
            @Override
            public ModelInfo info() {
                return script.info();
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                return script.chat(request, onDelta);
            }

            @Override
            public OptionalLong countTokens(ChatRequest request) {
                return OptionalLong.of(request.estimatedInputTokens() * 2);
            }
        };
        completed(agent(dense, lookup(digits(36_000)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(10_000))
                .build().run("Go"));
        long sent = script.requests().get(1).estimatedInputTokens() * 2;
        assertTrue(sent > 8_000 && sent <= 10_000, "sent " + sent);
    }

    @Test
    void saysWhereToReadOnWhenAPartIsShortened() {
        String large = digits(50_000);
        ScriptedModel model = ScriptedModel.byTurn(LOOK_UP.withUsage(new Usage(0, 5)),
                readResult("2", ",\"length\":16384"), text("Done"));
        completed(saving(model, lookup(large)).contextPolicy(ContextPolicy.defaults()
                .withMaxInputTokens(5_000).withResultSize(16_384, 1024))
                .build().run("x".repeat(13_600)));
        String part = lastResult(model.requests().get(2));
        Matcher header = Pattern.compile(
                "Bytes 0 to (\\d+) of 50000\\. Continue from offset (\\d+)\\.\n\n").matcher(part);
        assertTrue(header.lookingAt(), part);
        int end = Integer.parseInt(header.group(1));
        assertEquals(header.group(1), header.group(2));
        // The budget alone would allow 5,000, but the rest of the conversation takes most of it.
        assertTrue(end > 500 && end < 5_000, "shows " + end);
        assertEquals(large.substring(0, end), part.substring(header.end()));
    }

    @Test
    void goesByWhatAnInterceptorReallySent() {
        // The conversation outgrows the budget, but only its last messages are ever sent.
        ScriptedReply again = LOOK_UP.withUsage(new Usage(600, 5));
        ScriptedModel model = ScriptedModel.of(again, again, again, again, again, text("Done"));
        completed(agent(model, lookup("x".repeat(2000)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1500))
                .interceptModel((request, context, next) -> {
                    List<Message> all = request.messages();
                    return next.proceed(new ChatRequest(request.instructions(),
                            all.subList(Math.max(0, all.size() - 2), all.size()),
                            request.tools(), request.outputSchemaJson(),
                            request.maxOutputTokens()));
                }).build().run("Go"));
        assertEquals(6, model.requests().size());
    }

    @Test
    void ignoresTheUsageOfACallThatOnlyAnInterceptorAnswered() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedModel model = ScriptedModel.of(text("Done"));
        ScriptedReply cached = LOOK_UP.withUsage(new Usage(10, 5));
        completed(agent(model, lookup("x".repeat(1200)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1000))
                .interceptModel((request, context, next) -> calls.getAndIncrement() == 0
                        ? cached.respond(request, delta -> { }) : next.proceed(request))
                .build().run("x".repeat(3000)));
        // In full it would be more than the budget. Believing the 10 would have hidden that.
        ChatRequest sent = model.requests().getFirst();
        assertTrue(sent.estimatedInputTokens() <= 1000, "sent " + sent.estimatedInputTokens());
        assertTrue(lastResult(sent).startsWith("This result of lookup is too large"));
    }

    @Test
    void estimatesOtherScriptsWithMoreTokens() {
        ScriptedModel model = ScriptedModel.of(text("never"));
        assertInstanceOf(RunResult.LimitReached.class,
                budget(model, 1000).run("\u4E2D".repeat(1100)));
        assertEquals(List.of(), model.requests());
    }

    @Test
    void startsATurnFromWhatTheLastOneReported() {
        ScriptedModel model = ScriptedModel.of(text("One").withUsage(new Usage(980, 5)));
        Agent<String> agent = Agent.builder("agent").model(model).store(store)
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1000)).build();
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        completed(agent.run("x".repeat(2400), turn));
        RunResult.LimitReached<?> stopped = assertInstanceOf(
                RunResult.LimitReached.class, agent.run("x".repeat(200), turn));
        assertEquals(Limit.CONTEXT, stopped.limit());
    }

    @Test
    void leavesRoomForTheWholeAnswerIfTheWindowHasIt() {
        for (long[] windowAndBudget : new long[][] {{32_768, 13_492}, {8_192, 5_325}}) {
            ScriptedModel model = ScriptedModel.of(text("Done"))
                    .withContextWindow((int) windowAndBudget[0]);
            Agent<String> agent = agent(model).build();
            RunId run = completed(agent.run("Go")).run();
            assertEquals(windowAndBudget[1],
                    operations(Spec.record(agent, run), "model_call").getFirst()
                            .at("/request/context/budget").asLong());
        }
    }

    // Helpers

    private AgentBuilder<String> agent(ChatModel model, Tool... tools) {
        return Agent.builder("agent").model(model).tools(tools).store(store);
    }

    private AgentBuilder<String> saving(ChatModel model, Tool... tools) {
        return agent(model, tools).contentStore(contents);
    }

    private static Agent<String> budget(ChatModel model, long tokens) {
        return Agent.builder("agent").model(model)
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(tokens)).build();
    }

    private static Tool lookup(String result) {
        return tool("lookup", result);
    }

    private static Tool tool(String name, String result) {
        return Tools.of(name, "Does " + name, Item.class, ToolEffect.READ_ONLY,
                (item, context) -> result);
    }

    /** Calls {@code read_result} with the ID of the first preview in the conversation. */
    private static ScriptedReply readResult(String callId, String moreArguments) {
        return (request, onDelta) -> toolCalls(toolCall(callId, "read_result",
                "{\"id\":\"" + savedId(request) + "\"" + moreArguments + "}"))
                .respond(request, onDelta);
    }

    private static String savedId(ChatRequest request) {
        for (Message message : request.messages()) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolResult result) {
                    Matcher matcher = SAVED_ID.matcher(result.content());
                    if (matcher.find()) {
                        return matcher.group(1);
                    }
                }
            }
        }
        throw new AssertionError("No preview was sent");
    }

    private static String lastResult(ChatRequest request) {
        return ((Part.ToolResult) request.messages().getLast().parts().getFirst()).content();
    }

    private static <T> RunResult.Completed<T> completed(RunResult<T> result) {
        assertInstanceOf(RunResult.Completed.class, result);
        return (RunResult.Completed<T>) result;
    }

    private List<String> types(RunId run) {
        return store.read(run).stream().map(JournalEntry::type).toList();
    }

    private static List<JsonNode> operations(JsonNode record, String type) {
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode operation : record.path("operations")) {
            if (operation.path("type").asText().equals(type)) {
                found.add(operation);
            }
        }
        return found;
    }

    private static String digits(int length) {
        StringBuilder text = new StringBuilder(length + 10);
        for (int i = 0; text.length() < length; i++) {
            text.append(i).append(' ');
        }
        return text.substring(0, length);
    }

    /** A model that can count tokens, or fails to if the count is null. */
    private record Counting(ScriptedModel model, OptionalLong count, AtomicInteger counts)
            implements ChatModel {

        Counting(ScriptedModel model, OptionalLong count) {
            this(model, count, new AtomicInteger());
        }

        @Override
        public ModelInfo info() {
            return model.info();
        }

        @Override
        public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                throws ModelException {
            return model.chat(request, onDelta);
        }

        @Override
        public OptionalLong countTokens(ChatRequest request) throws ModelException {
            counts.incrementAndGet();
            if (count == null) {
                throw new ModelException("busy", true, null);
            }
            return count;
        }
    }

    /** A content store that loses or changes what it has, for as long as a test wants. */
    private static final class Tampered implements ContentStore {

        private final ContentStore inner;
        private boolean missing;
        private boolean changed;

        Tampered(ContentStore inner) {
            this.inner = inner;
        }

        @Override
        public void delete(RunId run) {
            inner.delete(run);
        }

        @Override
        public void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
            inner.saveBytes(run, ref, utf8);
        }

        @Override
        public Optional<StoredBytes> readBytes(
                RunId run, ContentRef ref, long offset, int length) {
            Optional<StoredBytes> stored = inner.readBytes(run, ref, offset, length);
            if (changed) {
                stored.ifPresent(found -> found.bytes()[0]++);
            }
            return missing ? Optional.empty() : stored;
        }
    }
}
