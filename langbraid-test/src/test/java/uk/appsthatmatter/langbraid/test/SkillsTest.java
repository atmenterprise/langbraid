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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.record.Redaction;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** Agents whose model loads skills when it needs them. */
@Timeout(60)
class SkillsTest {

    record Order(String id) {}

    private static final ProviderData SIGNED = new ProviderData("test", "{\"signature\":\"s\"}");
    private static final ModelInfo.Capability[] WITHOUT_ADDITIONS = {
            ModelInfo.Capability.TOOLS, ModelInfo.Capability.STRUCTURED_OUTPUT};

    private final RunStore store = new InMemoryRunStore();
    private final List<ChatRequest> requests = new CopyOnWriteArrayList<>();
    private final List<String> sent = new CopyOnWriteArrayList<>();

    /** Every entry, as 0.1.1 wrote it, which can't read anything else. */
    @Test
    void withoutSkillsTheJournalIsWhatItWasBefore() throws IOException {
        String expected = Files.readString(
                Path.of("src", "test", "resources", "journal-without-skills.txt"));
        for (AgentBuilder<String> each : List.of(plain(), plain().skills(Skills.of()))) {
            RunId run = each.build().run("Go").run();
            String journal = String.join("\n", store.read(run).stream()
                    .map(entry -> entry.type() + " " + entry.dataJson()).toList());
            assertEquals(expected.strip(), journal.replace(run.value(), "RUN"));
        }
    }

    private AgentBuilder<String> plain() {
        return Agent.builder("worker").instructions("Help").store(store)
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "refund", "{\"id\":\"7\"}")), text("Done")))
                .tools(tool("refund", ToolEffect.SIDE_EFFECT));
    }

    // What the model is given

    @Test
    void theModelSeesOnlyNamesAndDescriptionsUntilItLoadsASkill() {
        Agent<String> agent = agent(ScriptedModel.byTurn(
                load("1", "refunds"), call("2", "refund"), text("Done"))).build();
        RunResult<String> result = agent.run("Refund order 7");

        assertEquals("Done", assertInstanceOf(RunResult.Completed.class, result).output());
        ChatRequest first = requests.getFirst();
        assertTrue(first.instructions().startsWith("Help\n\n"), first.instructions());
        assertTrue(first.instructions().contains("\n- refunds: Use for refunds"));
        assertTrue(first.instructions().contains("\n- shipping: Use for parcels"));
        assertFalse(first.instructions().contains("Check the order"));
        assertEquals(List.of("lookup", "load_skill"), names(first.tools()));
        String loaded = lastResult(requests.get(1)).content();
        assertTrue(loaded.contains("Check the order"), loaded);
        assertTrue(loaded.contains("refund"), loaded);
        assertTrue(loaded.contains("policy.md"), loaded);
        assertFalse(loaded.contains("Within 30 days"), loaded);
        assertEquals(List.of("7"), sent);
    }

    @Test
    void addedToolsChangeNothingThatWasSentBefore() {
        agent(ScriptedModel.byTurn(
                load("1", "refunds"), call("2", "refund"), load("3", "shipping"),
                call("4", "ship"), text("Done"))).build().run("Go");

        assertTrue(requests.getFirst().toolAdditions().isEmpty());
        for (int i = 1; i < requests.size(); i++) {
            ChatRequest before = requests.get(i - 1);
            ChatRequest now = requests.get(i);
            assertEquals(before.instructions(), now.instructions());
            assertEquals(before.tools(), now.tools());
            assertEquals(before.messages(), now.messages().subList(0, before.messages().size()));
            assertEquals(before.toolAdditions(),
                    now.toolAdditions().subList(0, before.toolAdditions().size()));
        }
        ChatRequest last = requests.getLast();
        assertEquals(List.of(3, 7), last.toolAdditions().stream()
                .map(each -> each.afterMessage()).toList());
        assertEquals(List.of("refund"), names(last.toolAdditions().getFirst().tools()));
        assertEquals(List.of("ship"), names(last.toolAdditions().getLast().tools()));
        assertTrue(hasReasoning(last));
    }

    @Test
    void severalSkillsLoadedTogetherNeedOneNewSegment() {
        Agent<String> agent = agent(ScriptedModel.byTurn(
                loads(toolCall("1", "load_skill", "{\"name\":\"shipping\"}"),
                        toolCall("2", "load_skill", "{\"name\":\"refunds\"}")),
                call("3", "ship"), text("Done")).withCapabilities(WITHOUT_ADDITIONS)).build();
        RunId run = agent.run("Go").run();

        assertEquals(1, types(run).stream().filter("segment_started"::equals).count());
        assertEquals(0, types(run).stream().filter("tools_added"::equals).count());
        for (ChatRequest request : requests) {
            assertTrue(request.toolAdditions().isEmpty());
        }
        assertEquals(List.of("lookup", "load_skill", "refund", "ship"),
                names(requests.get(1).tools()));
        assertEquals(3, requests.get(1).messages().size(), "nothing but reasoning is left out");
        assertFalse(hasReasoning(requests.get(1)));
        assertEquals(requests.get(1).tools(), requests.get(2).tools());
        assertTrue(hasReasoning(requests.get(2)), "what was thought since is kept");
        JsonNode record = Spec.record(agent, run);
        assertEquals("tools_added", record.at("/run/segments/0/reason").asText());
        assertEquals(4, record.at("/run/segments/0/tools").size());
        assertEquals(2, record.at("/conversation/tools").size());
    }

    /** Every model that may get the request must accept added tools, not only the first. */
    @Test
    void aFallbackThatDoesNotAcceptAddedToolsDecides() {
        ScriptedModel replies = ScriptedModel.byTurn(load("1", "refunds"), text("Done"));
        Agent<String> agent = agent(FallbackModel.of(replies,
                replies.withCapabilities(WITHOUT_ADDITIONS).withName("test", "backup"))).build();
        RunId run = agent.run("Go").run();
        assertTrue(types(run).contains("segment_started"));
        assertFalse(types(run).contains("tools_added"));
    }

    @Test
    void loadingASkillAgainAddsNothing() {
        Agent<String> agent = agent(ScriptedModel.byTurn(
                load("1", "refunds"), load("2", "refunds"), text("Done"))).build();
        RunId run = agent.run("Go").run();
        assertEquals(1, requests.getLast().toolAdditions().size());
        assertEquals(1, types(run).stream().filter("tools_added"::equals).count());
        assertEquals(lastResult(requests.get(1)).content(),
                lastResult(requests.getLast()).content());
        assertEquals(1, Spec.record(agent, run).at("/run/skills").size());
    }

    @Test
    void readsResourcesAndExplainsMistakesWithoutFailing() {
        agent(ScriptedModel.byTurn(
                loads(toolCall("1", "load_skill",
                        "{\"name\":\"refunds\",\"resource\":\"policy.md\"}")),
                loads(toolCall("2", "load_skill", "{\"name\":\"nothing\"}")),
                loads(toolCall("3", "load_skill",
                        "{\"name\":\"refunds\",\"resource\":\"../../etc/passwd\"}")),
                loads(toolCall("4", "load_skill",
                        "{\"name\":\"shipping\",\"resource\":\"policy.md\"}")),
                loads(toolCall("5", "load_skill", "{}")),
                text("Done"))).build().run("Go");

        assertEquals("Within 30 days", lastResult(requests.get(1)).content());
        assertFalse(lastResult(requests.get(1)).error());
        Part.ToolResult unknown = lastResult(requests.get(2));
        assertTrue(unknown.error());
        assertTrue(unknown.content().contains("refunds, shipping"), unknown.content());
        Part.ToolResult outside = lastResult(requests.get(3));
        assertTrue(outside.error());
        assertTrue(outside.content().contains("policy.md"), outside.content());
        assertTrue(lastResult(requests.get(4)).error());
        assertTrue(lastResult(requests.get(5)).error());
        // Reading a resource doesn't load the skill.
        assertTrue(requests.getLast().toolAdditions().isEmpty());
    }

    @Test
    void aToolCannotBeCalledBeforeItsSkillIsLoaded() {
        agent(ScriptedModel.byTurn(
                // In the same turn is too early as well.
                loads(toolCall("1", "load_skill", "{\"name\":\"refunds\"}"),
                        toolCall("2", "refund", "{\"id\":\"1\"}"),
                        toolCall("3", "ship", "{\"id\":\"2\"}")),
                call("4", "refund"), text("Done"))).build().run("Go");
        List<Part> results = requests.get(1).messages().getLast().parts();
        assertFalse(((Part.ToolResult) results.get(0)).error());
        assertTrue(((Part.ToolResult) results.get(1)).error());
        assertTrue(((Part.ToolResult) results.get(2)).error());
        assertEquals(List.of("7"), sent);
    }

    @Test
    void anInterceptorThatRefusesASkillAlsoKeepsItsToolsAway() {
        Agent<String> agent = agent(ScriptedModel.byTurn(load("1", "refunds"), text("Done")))
                .interceptTools((call, context, next) -> {
                    next.proceed(call);
                    return ToolOutput.error("Not you");
                }).build();
        RunId run = agent.run("Go").run();
        assertFalse(types(run).contains("skill_loaded"));
        assertTrue(requests.getLast().toolAdditions().isEmpty());
    }

    @Test
    void applicationsCanReplaceTheTexts() {
        Prompts prompts = new Prompts() {
            @Override
            public String skillCatalogue(Map<String, String> descriptions) {
                return "Pick from " + descriptions.keySet();
            }

            @Override
            public String loadSkillDescription() {
                return "Picks";
            }

            @Override
            public String skillLoaded(String name, String instructions,
                    Collection<String> resources, Collection<String> tools) {
                return name + resources + tools;
            }
        };
        agent(ScriptedModel.byTurn(load("1", "refunds"), text("Done")))
                .prompts(prompts).build().run("Go");
        assertEquals("Help\n\nPick from [refunds, shipping]", requests.getFirst().instructions());
        assertEquals("Picks", requests.getFirst().tools().getLast().description());
        assertEquals("refunds[policy.md][refund]", lastResult(requests.getLast()).content());
    }

    // Rules for a skill's tools

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSkillsToolCanNeedApproval(boolean additions) {
        Agent<String> agent = agent(model(additions,
                load("1", "refunds"), call("2", "refund"), text("Done")))
                .requireApproval("refund").build();
        RunResult.AwaitingDecision<String> waiting = awaiting(agent.run("Go"));
        assertEquals("refund", waiting.pending().getFirst().toolName());
        assertEquals(List.of(), sent);
        RunResult<String> result = agent.resume(waiting.run(), List.of(
                waiting.pending().getFirst().replaceArguments("ann", "{\"id\":\"8\"}")));
        assertInstanceOf(RunResult.Completed.class, result);
        assertEquals(List.of("8"), sent);
    }

    @Test
    void aSkillsToolCanHaveAPolicy() {
        agent(ScriptedModel.byTurn(load("1", "shipping"), call("2", "track"),
                call("3", "track"), text("Done")))
                .skills(Skills.of(Skill.of("shipping", "Use for parcels", "Ship it")
                        .withTools(tool("track", ToolEffect.READ_ONLY))))
                .toolPolicy("track", ToolPolicy.none().withCache(5, Duration.ofMinutes(1)))
                .build().run("Go",
                        RunOptions.defaults().withUser("ann").withTenant("acme"));
        assertEquals(List.of("7"), sent, "the second call was answered from the cache");
    }

    @Test
    void findsNamesThatClashWhenTheAgentIsBuilt() {
        Skill refunds = Skill.of("refunds", "Use for refunds", "Check")
                .withTools(tool("refund", ToolEffect.SIDE_EFFECT));
        assertClash("refund", builder().skills(Skills.of(refunds,
                Skill.of("other", "Other", "Other")
                        .withTools(tool("refund", ToolEffect.READ_ONLY)))));
        assertClash("refund", builder().tools(tool("refund", ToolEffect.READ_ONLY))
                .skills(Skills.of(refunds)));
        assertClash("load_skill", builder().tools(tool("load_skill", ToolEffect.READ_ONLY))
                .skills(Skills.of(refunds)));
        for (String reserved : List.of("load_skill", "read_result", "submit_answer")) {
            String name = reserved.equals("submit_answer")
                    ? new Prompts() { }.outputToolName() : reserved;
            AgentBuilder<Order> typed = builder(ScriptedModel.of()
                    .withCapabilities(ModelInfo.Capability.TOOLS)).output(Order.class)
                    .contentStore(new InMemoryContentStore())
                    .skills(Skills.of(Skill.of("bad", "Bad", "Bad")
                            .withTools(tool(name, ToolEffect.READ_ONLY))));
            assertClash(name, typed);
        }
        assertThrows(IllegalArgumentException.class, () -> builder()
                .skills(Skills.of(refunds)).requireApproval("missing").build());
        assertThrows(IllegalArgumentException.class, () -> builder().skills(Skills.of(refunds))
                .toolPolicy("load_skill", ToolPolicy.none().withCache(5, Duration.ofMinutes(1)))
                .build());
        // The tools of a provider are only known when a run starts.
        Agent<String> provided = builder().skills(Skills.of(refunds))
                .toolProvider(run -> List.of(tool("refund", ToolEffect.READ_ONLY))).build();
        assertThrows(RuntimeException.class, () -> provided.run("Go"));
        // Without skills the name is free.
        builder().tools(tool("load_skill", ToolEffect.READ_ONLY)).build();
    }

    private static void assertClash(String name, AgentBuilder<?> builder) {
        String message = assertThrows(IllegalArgumentException.class, builder::build)
                .getMessage();
        assertTrue(message.contains(name), message);
    }

    // Context

    @Test
    void countsTheCatalogueAndShortensLargeInstructions() {
        Skill large = Skill.of("large", "Use for all", "Read this. ".repeat(3000))
                .withTools(tool("refund", ToolEffect.SIDE_EFFECT));
        Agent<String> agent = agent(ScriptedModel.byTurn(
                load("1", "large"), call("2", "refund"), text("Done")))
                .skills(Skills.of(large)).contentStore(new InMemoryContentStore())
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(2000)).build();
        RunId run = agent.run("Go").run();

        assertEquals(List.of("7"), sent);
        for (ChatRequest request : requests) {
            assertTrue(request.estimatedInputTokens() <= 2000);
        }
        assertTrue(lastResult(requests.get(1)).content().contains("read_result"));
        JsonNode context = Spec.record(agent, run).at("/operations/0/request/context/sections");
        assertEquals(List.of("instructions", "skills", "tools", "input"),
                context.valueStream().map(each -> each.path("name").asText()).toList());
    }

    /** What a loaded skill said is gone after a summary, so the model is told to read it again. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSummaryKeepsTheToolsAndSaysWhichSkillsToLoadAgain(boolean additions) {
        ScriptedReply[] replies = new ScriptedReply[12];
        for (int i = 0; i < replies.length; i++) {
            replies[i] = i == 0 ? load("0", "refunds") : i < 10 ? call("" + i, "lookup")
                    : i == 10 ? call("10", "refund") : text("Done");
        }
        Agent<String> agent = agent(summarising(model(additions, replies), replies))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1500))
                .compactor(Compactor.summarising()).build();
        RunResult<String> result = agent.run("Go");

        assertInstanceOf(RunResult.Completed.class, result);
        assertEquals(List.of("10"), sent);
        ChatRequest last = requests.getLast();
        String first = last.messages().getFirst().text();
        assertTrue(first.contains("A summary"), first);
        assertTrue(first.contains("call load_skill again"), first);
        assertEquals(List.of("lookup", "load_skill", "refund"), names(last.tools()));
        assertTrue(last.toolAdditions().isEmpty());
        JsonNode record = Spec.record(agent, result.run());
        assertEquals("sha256:", record.at("/run/skills/0/contentHash").asText().substring(0, 7));
    }

    // Conversations

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLaterTurnStillHasTheSkill(boolean additions) {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        Agent<String> agent = agent(model(additions, load("1", "refunds"), text("Ready"),
                call("3", "refund"), text("Done"))).build();
        agent.run("Get ready", turn);
        RunId run = agent.run("Refund order 7", turn).run();

        assertEquals(List.of("7"), sent);
        ChatRequest before = requests.get(1);
        ChatRequest after = requests.get(2);
        assertEquals(before.tools(), after.tools());
        assertEquals(before.toolAdditions(), after.toolAdditions());
        assertEquals(additions ? 1 : 0, after.toolAdditions().size());
        assertEquals(before.messages(), after.messages().subList(0, before.messages().size()));
        assertFalse(types(run).contains("segment_started"));
        JsonNode record = Spec.record(agent, run);
        assertEquals("refunds", record.at("/run/skills/0/name").asText());
        assertFalse(record.at("/run/skills/0").has("loadedBy"));
        assertTrue(RunTimeline.render(agent.runRecord(run))
                .contains("refunds, loaded in an earlier turn"));
    }

    @Test
    void anotherModelStartsTheNextTurnWithTheTools() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        ScriptedReply[] replies = {load("1", "refunds"), text("Ready"),
                call("3", "refund"), text("Done"), call("5", "refund"), text("Done")};
        agent(ScriptedModel.byTurn(replies)).build().run("Get ready", turn);
        agent(ScriptedModel.byTurn(replies).withName("test", "other")
                .withCapabilities(WITHOUT_ADDITIONS)).build().run("Refund order 7", turn);
        ChatRequest second = requests.get(2);
        assertEquals(List.of("lookup", "load_skill", "refund"), names(second.tools()));
        assertTrue(second.toolAdditions().isEmpty());
        assertFalse(hasReasoning(second));

        // Back to the first model, which now has the tools from the start as well.
        agent(ScriptedModel.byTurn(replies)).build().run("Refund order 7 again", turn);
        assertEquals(second.tools(), requests.getLast().tools());
        assertTrue(requests.getLast().toolAdditions().isEmpty());
        assertEquals(List.of("7", "7"), sent);
    }

    /** An agent that lacks the skill can take a turn in between. */
    @Test
    void aTurnOfAnAgentWithoutTheSkillDoesNotUnloadIt() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        ScriptedReply[] replies = {load("1", "refunds"), text("Ready"), text("Hello"),
                call("4", "refund"), text("Done")};
        agent(ScriptedModel.byTurn(replies)).build().run("Get ready", turn);
        builder(recording(ScriptedModel.byTurn(replies))).build().run("Hello", turn);
        assertEquals(List.of("lookup"), names(requests.get(2).tools()));
        assertTrue(requests.get(2).toolAdditions().isEmpty());
        agent(ScriptedModel.byTurn(replies)).build().run("Refund order 7", turn);
        assertEquals(List.of("7"), sent);
    }

    /** Also if what is read of that turn starts with everything that came before it. */
    @Test
    void aSegmentOfAnAgentWithoutTheSkillDoesNotUnloadIt() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        ScriptedReply[] replies = {load("1", "refunds"), text("Ready"),
                load("3", "other"), text("Hello"), call("5", "refund"), text("Done")};
        agent(ScriptedModel.byTurn(replies)).build().run("Get ready", turn);
        RunId other = agent(model(false, replies)).skills(Skills.of(
                Skill.of("other", "Other", "Other").withTools(tool("more", ToolEffect.READ_ONLY))))
                .build().run("Hello", turn).run();
        assertTrue(types(other).contains("segment_started"));
        assertEquals(List.of("lookup", "load_skill", "more"), names(requests.getLast().tools()));
        agent(ScriptedModel.byTurn(replies)).build().run("Refund order 7", turn);
        assertEquals(List.of("lookup", "load_skill", "refund"),
                names(requests.getLast().tools()));
        assertEquals(List.of("7"), sent);
    }

    /** The ID of a saved result says something about its content. */
    @Test
    void redactsTheIdOfAResultFromAToolThatAnEarlierTurnAdded() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        Tool salaries = Tools.of("salaries", "Salaries", Order.class, ToolEffect.READ_ONLY,
                (order, context) -> "secret ".repeat(20_000));
        InMemoryContentStore contents = new InMemoryContentStore();
        ScriptedReply read = (request, onDelta) -> {
            Matcher id = Pattern.compile("sha256:[0-9a-f]+|\\b[0-9a-f]{16,}\\b").matcher(
                    ((Part.ToolResult) request.messages().get(4).parts().getFirst()).content());
            assertTrue(id.find(), request.messages().get(4).toString());
            return toolCalls(toolCall("5", "read_result",
                    "{\"id\":\"" + id.group() + "\",\"offset\":-1,\"length\":5}"))
                    .respond(request, onDelta);
        };
        Agent<String> agent = agent(ScriptedModel.byTurn(load("1", "pay"), call("2", "salaries"),
                text("Ready"), read, text("Done")))
                .skills(Skills.of(Skill.of("pay", "Use for pay", "Look").withTools(salaries)))
                .requireApproval("read_result").contentStore(contents).build();
        agent.run("Get ready", turn);
        RunResult.AwaitingDecision<String> waiting = awaiting(agent.run("Read it", turn));
        String arguments = waiting.pending().getFirst().argumentsJson();
        String id = arguments.split("\"")[3];
        assertTrue(agent.runRecord(waiting.run()).toJson().contains(id));
        String json = new RunRecordExporter(store).export(waiting.run(), (field, tool) ->
                field == Redaction.Field.TOOL_RESULT && "salaries".equals(tool)
                        ? Optional.of("private") : Optional.empty()).toJson();
        Spec.check("run-record", json);
        assertFalse(json.contains(id), json);
    }

    // Resuming

    /** At every point, a run must go on the same from its checkpoint as from everything. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesTheSameFromACheckpointAsFromTheWholeJournal(boolean additions) {
        ScriptedReply[] replies = new ScriptedReply[16];
        for (int i = 0; i < replies.length; i++) {
            replies[i] = switch (i) {
                case 0 -> load("0", "refunds");
                case 1 -> text("Ready");
                case 2, 13 -> load("" + i, "shipping");
                case 14 -> call("14", "ship");
                case 15 -> text("Done");
                default -> call("" + i, i % 4 == 0 ? "refund" : "lookup");
            };
        }
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        RunId before = agent(model(additions, replies)).build().run("Get ready", turn).run();
        RunId run = compacting(additions, replies).build().run("Go", turn).run();
        List<JournalEntry> journal = store.read(run);
        assertTrue(types(run).contains("segment_started"));
        for (int size = 1; size < journal.size(); size++) {
            String type = journal.get(size - 1).type();
            // The others are always saved together with what follows them.
            if (!List.of("model_call_finished", "context_assembled", "skill_loaded",
                    "tool_requested").contains(type)
                    && !(type.equals("tool_finished")
                            && !journal.get(size).type().equals("skill_loaded"))) {
                continue;
            }
            List<List<ChatRequest>> both = new ArrayList<>();
            List<List<String>> written = new ArrayList<>();
            for (boolean whole : List.of(true, false)) {
                Copy copy = new Copy(whole);
                copy.append(before, 0, store.read(before));
                copy.append(run, 0, journal.subList(0, size));
                requests.clear();
                RunResult<String> result = compacting(additions, replies).store(copy).build()
                        .resume(run);
                assertInstanceOf(RunResult.Completed.class, result, "after " + size);
                both.add(List.copyOf(requests));
                written.add(copy.read(run).stream()
                        .map(entry -> entry.type() + entry.dataJson()).toList());
            }
            assertEquals(both.getFirst(), both.getLast(), "after " + size);
            assertEquals(written.getFirst(), written.getLast(), "after " + size);
        }
    }

    private AgentBuilder<String> compacting(boolean additions, ScriptedReply... replies) {
        return agent(summarising(model(additions, replies), replies))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1500))
                .compactor(Compactor.summarising());
    }

    /** The model that a run goes on with can be one that doesn't accept what was sent. */
    @Test
    void startsANewSegmentIfTheModelNoLongerAcceptsAddedTools() {
        ScriptedReply[] replies = {load("1", "refunds"), call("2", "refund"), text("Done")};
        RunResult.AwaitingDecision<String> waiting = awaiting(agent(ScriptedModel.byTurn(replies))
                .requireApproval("refund").build().run("Go"));
        Agent<String> other = agent(model(false, replies)).requireApproval("refund").build();
        other.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));
        assertEquals(List.of("7"), sent);
        assertTrue(requests.getLast().toolAdditions().isEmpty());
        assertEquals(List.of("lookup", "load_skill", "refund"),
                names(requests.getLast().tools()));
        assertTrue(types(waiting.run()).contains("segment_started"));
    }

    /** A model that is changed and changed back before it answers must not get a tool twice. */
    @Test
    void neverAddsAToolTwice() {
        RunOptions turn = RunOptions.defaults().withConversation(ConversationId.random());
        ScriptedReply[] replies = {load("1", "refunds"), text("Ready"), text("Hello"),
                call("4", "refund"), text("Done")};
        ScriptedModel first = ScriptedModel.byTurn(replies);
        Agent<String> agent = agent(first).build();
        agent.run("Get ready", turn);
        Dying dying = new Dying(store);
        dying.failAt = "model_call_started";
        assertThrows(Died.class, () -> agent(first).store(dying).build().run("Hello", turn));
        RunId run = dying.last;
        dying.failAt = "model_call_finished";
        assertThrows(Died.class, () -> agent(first.withName("test", "other")).store(dying).build()
                .resume(run));
        assertTrue(types(run).contains("tools_added"));

        assertInstanceOf(RunResult.Completed.class, agent.resume(run));
        agent.run("Refund order 7", turn);
        assertEquals(List.of("7"), sent);
        assertEquals(1, requests.getLast().toolAdditions().size());
        assertEquals(3, requests.getLast().toolAdditions().getFirst().afterMessage());
    }

    @Test
    void aChangedSkillIsAChangedAgent() {
        ScriptedReply[] replies = {load("1", "refunds"), call("2", "refund"), text("Done")};
        RunResult.AwaitingDecision<String> waiting = awaiting(agent(ScriptedModel.byTurn(replies))
                .requireApproval("refund").build().run("Go"));
        Skill changed = Skill.of("refunds", "Use for refunds", "New rules").withTools(
                tool("refund", ToolEffect.SIDE_EFFECT), tool("credit", ToolEffect.SIDE_EFFECT));
        Agent<String> agent = agent(ScriptedModel.byTurn(replies))
                .skills(Skills.of(changed)).requireApproval("refund").build();
        List<Decision> approval =
                List.of(waiting.pending().getFirst().approve("ann"));
        assertThrows(ChangedAgentException.class, () -> agent.resume(waiting.run(), approval));
        agent.resume(waiting.run(), approval, RunOptions.defaults().allowingChangedAgent());
        assertEquals(List.of("7"), sent);
        assertEquals(List.of("lookup", "load_skill", "refund", "credit"),
                names(requests.getLast().tools()));
        assertTrue(requests.getLast().toolAdditions().isEmpty());
        Spec.record(agent, waiting.run());
    }

    @Test
    void aSkillThatIsGoneTakesItsToolsWithIt() {
        ScriptedReply[] replies = {load("1", "refunds"), call("2", "lookup"), text("Done")};
        RunResult.AwaitingDecision<String> waiting = awaiting(agent(ScriptedModel.byTurn(replies))
                .requireApproval("lookup").build().run("Go"));
        Agent<String> agent = builder(recording(ScriptedModel.byTurn(replies)))
                .requireApproval("lookup").build();
        agent.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")),
                RunOptions.defaults().allowingChangedAgent());
        assertEquals(List.of("lookup"), names(requests.getLast().tools()));
        assertTrue(requests.getLast().toolAdditions().isEmpty());
        Spec.record(agent, waiting.run());
    }

    // Other runs

    @Test
    void anAgentUsedAsAToolAndInAGraphCanHaveSkills() {
        Agent<String> worker = agent(ScriptedModel.byTurn(
                load("1", "refunds"), call("2", "refund"), text("Refunded")))
                .requireApproval("refund").build();
        Tool asTool = worker.asTool("Refunds");
        assertEquals(ToolEffect.SIDE_EFFECT, asTool.spec().effect());
        Agent<String> caller = Agent.builder("caller").store(store).tools(asTool)
                .model(ScriptedModel.byTurn(toolCalls(
                        toolCall("w", "worker", "{\"input\":\"Go\"}")), text("Good"))).build();
        RunResult.AwaitingDecision<String> waiting = awaiting(caller.run("Go"));
        RunResult<String> result = caller.resume(waiting.run(), List.of(waiting.pending()
                .getFirst().replaceArguments("ann", "{\"id\":\"9\"}")));
        assertEquals("Good", assertInstanceOf(RunResult.Completed.class, result).output());
        assertEquals(List.of("9"), sent);

        Graph<Order> graph = Graph.builder("graph", Order.class).store(store)
                .agent("work", worker, Order::id, (order, answer) -> new Order(answer))
                .start("work").edge("work", Graph.END).build();
        RunResult<Order> paused = graph.run(new Order("7"));
        assertInstanceOf(RunResult.AwaitingDecision.class, paused);
        RunResult<Order> done = graph.resume(paused.run(), List.of(
                ((RunResult.AwaitingDecision<Order>) paused).pending().getFirst()
                        .approve("ann")));
        assertEquals(new Order("Refunded"),
                assertInstanceOf(RunResult.Completed.class, done).output());
        assertEquals(List.of("9", "7"), sent);
    }

    /** The record alone says what each call was sent, and which call loaded what. */
    @Test
    void theRecordAndTimelineShowSkillsAndAddedTools() {
        Agent<String> agent = agent(ScriptedModel.byTurn(
                load("1", "refunds"), call("2", "refund"), text("Done"))).build();
        RunId run = agent.run("Go").run();
        JsonNode record = Spec.record(agent, run);
        JsonNode skill = record.at("/run/skills/0");
        assertEquals("refunds", skill.path("name").asText());
        assertEquals(record.at("/operations/1/id").asText(), skill.path("loadedBy").asText());
        assertEquals(2, record.at("/conversation/tools").size());
        assertEquals(3, record.at("/conversation/toolAdditions/0/afterMessage").asInt());
        assertEquals("refund",
                record.at("/conversation/toolAdditions/0/tools/0/name").asText());
        String timeline = RunTimeline.render(agent.runRecord(run));
        assertTrue(timeline.contains("skill refunds sha256:"), timeline);
        assertTrue(timeline.contains("tools refund"), timeline);
    }

    // Helpers

    private AgentBuilder<String> builder() {
        return builder(ScriptedModel.of());
    }

    private AgentBuilder<String> builder(ChatModel model) {
        return Agent.builder("worker").model(model).instructions("Help").store(store)
                .tools(Tools.of("lookup", "Looks up", Order.class, ToolEffect.READ_ONLY,
                        (order, context) -> "Order " + order.id() + ".".repeat(800)));
    }

    private AgentBuilder<String> agent(ChatModel model) {
        return builder(recording(model)).skills(Skills.of(
                Skill.of("refunds", "Use for refunds", "Check the order, then refund it.")
                        .withResource("policy.md", "Within 30 days")
                        .withTools(tool("refund", ToolEffect.SIDE_EFFECT)),
                Skill.of("shipping", "Use for parcels", "Ship it")
                        .withTools(tool("ship", ToolEffect.IDEMPOTENT))));
    }

    private Tool tool(String name, ToolEffect effect) {
        return Tools.of(name, "Does " + name, Order.class, effect, (order, context) -> {
            sent.add(order.id());
            return name + " ok";
        });
    }

    private static ScriptedModel model(boolean additions, ScriptedReply... replies) {
        ScriptedModel model = ScriptedModel.byTurn(replies);
        return additions ? model : model.withCapabilities(WITHOUT_ADDITIONS);
    }

    /** The call's ID is also the number of the reply, except where a test says otherwise. */
    private static ScriptedReply load(String id, String skill) {
        return loads(toolCall(id, "load_skill", "{\"name\":\"" + skill + "\"}"));
    }

    private static ScriptedReply loads(Part.ToolCall... calls) {
        List<Part> parts = new ArrayList<>();
        parts.add(new Part.Reasoning("Hm", SIGNED));
        parts.addAll(List.of(calls));
        return ScriptedReply.message(StopReason.TOOL_CALLS, parts.toArray(Part[]::new));
    }

    private static ScriptedReply call(String id, String tool) {
        String order = Integer.parseInt(id) >= 10 ? id : "7";
        return loads(toolCall(id, tool, "{\"id\":\"" + order + "\"}"));
    }

    private ChatModel recording(ChatModel model) {
        return with(model.info(), (request, onDelta) -> {
            requests.add(request);
            return model.chat(request, onDelta);
        });
    }

    /** Finds its reply by the latest call, because a summary changes how many messages there are. */
    private static ChatModel summarising(ChatModel model, ScriptedReply... replies) {
        return with(model.info(), (request, onDelta) -> {
            if (request.tools().isEmpty()) {
                return text("A summary").respond(request, onDelta);
            }
            Part last = request.messages().getLast().parts().getLast();
            int next = last instanceof Part.ToolResult result
                    ? Integer.parseInt(result.callId()) + 1
                    : request.messages().size() == 1 ? 0 : 2;
            return replies[next].respond(request, onDelta);
        });
    }

    private static ChatModel with(ModelInfo info, ScriptedReply reply) {
        return new ChatModel() {
            @Override
            public ModelInfo info() {
                return info;
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                return reply.respond(request, onDelta);
            }
        };
    }

    private static List<String> names(List<ToolSpec> tools) {
        return tools.stream().map(ToolSpec::name).toList();
    }

    private static Part.ToolResult lastResult(ChatRequest request) {
        return (Part.ToolResult) request.messages().getLast().parts().getLast();
    }

    private static boolean hasReasoning(ChatRequest request) {
        return request.messages().stream().map(Message::parts).flatMap(List::stream)
                .anyMatch(Part.Reasoning.class::isInstance);
    }

    private List<String> types(RunId run) {
        return store.read(run).stream().map(JournalEntry::type).toList();
    }

    private static RunResult.AwaitingDecision<String> awaiting(RunResult<String> result) {
        assertInstanceOf(RunResult.AwaitingDecision.class, result);
        return (RunResult.AwaitingDecision<String>) result;
    }

    private static final class Died extends Error {

        private static final long serialVersionUID = 1L;
    }

    /** Stops the process before it saves an entry of one type, and everything after it. */
    private static final class Dying implements RunStore {

        private final RunStore inner;
        private String failAt;
        private boolean dead;
        private RunId last;

        Dying(RunStore inner) {
            this.inner = inner;
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            if (entries.stream().anyMatch(entry -> entry.type().equals(failAt))) {
                dead = true;
            }
            if (dead && entries.stream().noneMatch(
                    entry -> entry.type().equals("run_resumed"))) {
                throw new Died();
            }
            dead = false;
            if (entries.getFirst().type().equals("run_started")) {
                last = run;
            }
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }
    }

    /** Can hide that a journal has segments, so that a resume has to read all of it. */
    private static final class Copy implements RunStore {

        private final RunStore inner = new InMemoryRunStore();
        private final boolean readsAll;

        Copy(boolean readsAll) {
            this.readsAll = readsAll;
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public List<JournalEntry> readFromLast(RunId run, String type) {
            return readsAll && type.equals("segment_started")
                    ? List.of() : inner.readFromLast(run, type);
        }
    }
}
