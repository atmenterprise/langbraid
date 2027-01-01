// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.model.ModelLimiter;
import uk.appsthatmatter.langbraid.core.model.Price;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolFunction;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.StoredRuns.Item;
import uk.appsthatmatter.langbraid.test.StoredRuns.Order;

/** Writes one run for each feature that 0.1.1 doesn't have. {@code run-rolling.sh} runs it. */
class StoredWithNewFeaturesTest {

    private static final ScriptedReply SAVE_NOTE =
            toolCalls(toolCall("c1", "save_note", "{\"id\":\"3\"}"));

    private final Map<String, BiConsumer<StoredRuns, RunOptions>> features = new LinkedHashMap<>();

    @Test
    void writesTheJournals() {
        addRuns();
        addAgents();
        StoredRunsFile.write(Path.of(System.getProperty("langbraid.stored-runs.write")), features);
    }

    /** The agents and graphs are those of 0.1.1; only the options differ. */
    private void addRuns() {
        features.put("user", (runs, options) ->
                runs.filer().run("File item 7", options.withUser("ana")));
        features.put("tenant", (runs, options) ->
                runs.filer().run("File item 7", options.withTenant("acme")));
        features.put("conversation", (runs, options) -> runs.filer().run("File item 7",
                options.withConversation(new ConversationId("chat"))));
        features.put("graph-user", (runs, options) -> runs.approvedOrders()
                .run(new Order("tea", List.of()), options.withUser("ana")));
        features.put("resumed-by-a-user", (runs, options) -> {
            var waiting = runs.filer().run("File item 7", options);
            runs.filer().resume(waiting.run(), StoredRuns.approveAll(waiting),
                    RunOptions.defaults().withUser("ana").withTenant("acme"));
        });
        features.put("resumed-with-a-changed-agent", (runs, options) -> {
            var waiting = runs.filer().run("File item 7", options);
            runs.filerWith(StoredRuns.saveThenAnswer()).instructions("File it well.").build()
                    .resume(waiting.run(), StoredRuns.approveAll(waiting),
                            RunOptions.defaults().allowingChangedAgent());
        });
    }

    private void addAgents() {
        features.put("cached-tokens", (runs, options) -> runs.filerWith(ScriptedModel.byTurn(
                        toolCalls(toolCall("c1", "save", "{\"id\":\"7\"}"))
                                .withUsage(new Usage(10, 5, 3, 2)), text("Filed")))
                .build().run("File item 7", options));
        features.put("cache-price", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .prices(Prices.builder("USD").price("test", "scripted",
                                Price.perMillionTokens("3", "15").withCacheReads("0.3")).build())
                        .build().run("File item 7", options));
        features.put("context-window", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer().withContextWindow(100_000))
                        .build().run("File item 7", options));
        features.put("context-window-without-limit", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer().withContextWindow(100_000))
                        .contextPolicy(ContextPolicy.unlimited())
                        .build().run("File item 7", options));
        features.put("context-budget", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(10_000))
                        .build().run("File item 7", options));
        features.put("context-limit", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1))
                        .build().run("File item 7", options));
        features.put("large-result", (runs, options) ->
                runs.readerWith(StoredRuns.lookupThenAnswer())
                        .contentStore(new InMemoryContentStore())
                        .interceptTools((call, context, next) -> ToolOutput.of("x".repeat(100_000)))
                        .build().run("Find item 1", options));
        features.put("content-store-unused", (runs, options) ->
                runs.readerWith(StoredRuns.lookupThenAnswer())
                        .contentStore(new InMemoryContentStore())
                        .build().run("Find item 1", options));
        features.put("compaction", (runs, options) -> runs.readerWith(
                        ScriptedModel.of(
                                toolCalls(toolCall("c1", "lookup", "{\"id\":\"1\"}")),
                                toolCalls(toolCall("c2", "lookup", "{\"id\":\"2\"}")),
                                text("Found it")))
                .interceptTools((call, context, next) -> ToolOutput.of("x ".repeat(1_500)))
                .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(1_800))
                .compactor(compaction -> "Looked up 1")
                .build().run("Find item 1", options));
        features.put("skills-unused", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer()).skills(skills())
                        .build().run("File item 7", options));
        features.put("skill-loaded", (runs, options) -> runs.filerWith(ScriptedModel.byTurn(
                        toolCalls(toolCall("s1", "load_skill", "{\"name\":\"filing\"}")),
                        text("Filed")))
                .skills(skills()).build().run("File item 7", options));
        features.put("tool-search-unused", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .toolSelector(ToolSelector.search(), "save")
                        .build().run("File item 7", options));
        features.put("tools-found", (runs, options) -> runs.filerWith(ScriptedModel.byTurn(
                        toolCalls(toolCall("t1", "search_tools", "{\"query\":\"save\"}")),
                        text("Filed")))
                .toolSelector(ToolSelector.search()).build().run("File item 7", options));
        features.put("tools-selected", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .toolSelector(selection -> List.of("save"))
                        .build().run("File item 7", options));
        features.put("tool-policy", (runs, options) ->
                runs.filerWith(StoredRuns.saveThenAnswer())
                        .toolPolicy("save", ToolPolicy.none().withTimeout(Duration.ofSeconds(5))
                                .withMaxConcurrentCalls(1)
                                .withCircuitBreaker(3, Duration.ofMinutes(1)))
                        .build().run("File item 7", options));
        features.put("model-limiter", (runs, options) -> runs.filerWith(
                        ModelLimiter.builder().maxConcurrentCalls(1).build()
                                .limit(StoredRuns.saveThenAnswer()))
                .build().run("File item 7", options));
        features.put("timed-out-side-effect", (runs, options) ->
                noteWith(runs, (item, context) -> {
                    Thread.sleep(10_000);
                    return "late";
                }).run("Note item 3", options));
        features.put("unknown-outcome", (runs, options) ->
                noteWith(runs, (item, context) -> {
                    throw new OutcomeUnknownException("The connection broke", null);
                }).run("Note item 3", options));
        features.put("branch-limit", (runs, options) -> runs.branching().maxParallelBranches(1)
                .build().run(new Order("tea", List.of()), options));
    }

    private static Skills skills() {
        return Skills.of(Skill.of("filing", "How to file", "File under F."));
    }

    /** Defined as {@link StoredRuns#writer()}, but its tool doesn't say what it did. */
    private static Agent<String> noteWith(StoredRuns runs, ToolFunction<Item> save) {
        return Agent.builder("writer").instructions("Write notes.")
                .model(ScriptedModel.byTurn(SAVE_NOTE, text("Saved")))
                .tools(Tools.of("save_note", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                        save))
                .toolPolicy("save_note", ToolPolicy.none().withTimeout(Duration.ofMillis(200)))
                .store(runs.store).build();
    }
}
