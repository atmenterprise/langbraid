// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.AgentBuilder;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.skill.Skills;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSelector;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * The release criterion of 0.1.2: an agent with 50 skills and 200 tools uses no more context than
 * one with 10 tools. Both agents do the same work with the same tools, whose descriptions and
 * schemas together have about 460 characters each. Sizes are the estimate that the context budget
 * starts from.
 */
@Timeout(60)
class ManyToolsTest {

    private static final List<String> THINGS = List.of("invoice", "customer", "ticket", "parcel",
            "order", "refund", "contract", "supplier", "campaign", "employee", "calendar_event",
            "document", "payment", "subscription", "warehouse_item", "incident", "repository",
            "survey", "vehicle", "booking");
    private static final List<String> ACTIONS = List.of("list", "get", "create", "update",
            "delete", "search", "export", "archive", "assign", "comment_on");
    private static final String INSTRUCTIONS = "You help the staff of a mid-sized company with"
            + " questions about customers, orders and payments. Check facts with your tools.";

    /** One search that finds as much as it can, a skill, and two calls of what was found. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fiftySkillsAndTwoHundredToolsUseNoMoreContextThanTenTools(boolean additions) {
        List<Tool> tools = tools();
        List<Long> many = run(additions, ManyToolsTest::searching, SEARCH_AND_LOAD, GET, EXPORT,
                text("Done"));
        List<Long> ten = run(additions, builder -> builder.tools(tools.subList(0, 10)),
                GET, EXPORT, text("Done"));
        List<Long> all = run(additions, builder -> builder.tools(tools).skills(skills()),
                text("Done"));

        String sizes = "many: " + many + ", ten: " + ten + ", everything: " + all;
        assertTrue(many.getFirst() <= ten.getFirst() / 2, sizes);
        // The largest of its calls is smaller than the smallest of the other agent.
        assertTrue(many.getLast() <= ten.getFirst(), sizes);
        assertTrue(all.getFirst() > 20 * many.getLast(), sizes);
    }

    /**
     * Where the criterion ends: every tool that is found stays, so the more a run searches, the
     * more it uses. What it never searched for still costs nothing.
     */
    @Test
    void everyFurtherSearchAddsOnlyWhatItFinds() {
        List<Long> one = run(true, ManyToolsTest::searching, SEARCH_AND_LOAD, GET, EXPORT,
                text("Done"));
        List<Long> three = run(true, ManyToolsTest::searching, SEARCH_AND_LOAD, GET, EXPORT,
                toolCalls(toolCall("5", "search_tools", "{\"query\":\"update customer\"}")),
                toolCalls(toolCall("6", "search_tools", "{\"query\":\"assign ticket\"}")),
                text("Done"));
        List<Long> ten = run(true, builder -> builder.tools(tools().subList(0, 10)),
                GET, EXPORT, text("Done"));
        String sizes = "one: " + one + ", three: " + three + ", ten: " + ten;
        assertTrue(three.getLast() - one.getLast() <= 2 * (3 * 120 + 50), sizes);
        assertTrue(three.getLast() > ten.getLast(), sizes);
    }

    private static final ScriptedReply SEARCH_AND_LOAD = toolCalls(
            toolCall("1", "search_tools", "{\"query\":\"get or export an invoice\"}"),
            toolCall("2", "load_skill", "{\"name\":\"invoice-disputes\"}"));
    private static final ScriptedReply GET =
            toolCalls(toolCall("3", "get_invoice", "{\"id\":\"7\"}"));
    private static final ScriptedReply EXPORT =
            toolCalls(toolCall("4", "export_invoice", "{\"id\":\"7\"}"));

    private static AgentBuilder<String> searching(AgentBuilder<String> builder) {
        return builder.tools(tools()).skills(skills()).toolSelector(ToolSelector.search());
    }

    @Test
    void theAgentIsAsLargeAsTheCriterionSays() {
        List<Tool> tools = tools();
        assertEquals(200, tools.size());
        assertEquals(50, skills().all().size());
        long size = tools.stream().map(Tool::spec).mapToLong(ManyToolsTest::size).sum() / 200;
        assertTrue(size > 400 && size < 500, "average " + size);
    }

    private interface Setup {
        AgentBuilder<String> on(AgentBuilder<String> builder);
    }

    /** The estimated tokens of each request. */
    private static List<Long> run(boolean additions, Setup setup, ScriptedReply... replies) {
        List<Long> sizes = new CopyOnWriteArrayList<>();
        ScriptedModel scripted = ScriptedModel.byTurn(replies);
        ChatModel model = additions ? scripted
                : scripted.withCapabilities(ModelInfo.Capability.TOOLS);
        Agent<String> agent = setup.on(Agent.builder("staff").instructions(INSTRUCTIONS)
                .model(new ChatModel() {
                    @Override
                    public ModelInfo info() {
                        return model.info();
                    }

                    @Override
                    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                            throws ModelException {
                        sizes.add(request.estimatedInputTokens());
                        return model.chat(request, onDelta);
                    }
                })).build();
        assertInstanceOf(RunResult.Completed.class, agent.run("Why is invoice 7 so high?"));
        return List.copyOf(sizes);
    }

    private static long size(ToolSpec tool) {
        return tool.name().length() + tool.description().length()
                + tool.inputSchemaJson().length();
    }

    private static List<Tool> tools() {
        List<Tool> tools = new ArrayList<>();
        for (String thing : THINGS) {
            String words = thing.replace('_', ' ');
            for (String action : ACTIONS) {
                tools.add(new Described(new ToolSpec(action + "_" + thing,
                        "Use this to " + action.replace('_', ' ') + " a " + words
                                + " in the company's system. Returns the " + words
                                + " as JSON with its id, status and last change.",
                        "{\"type\":\"object\",\"properties\":{"
                                + "\"id\":{\"type\":\"string\",\"description\":\"The id of the "
                                + words + "\"},"
                                + "\"fields\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},"
                                + "\"description\":\"Which fields to return. All if left out.\"},"
                                + "\"dry_run\":{\"type\":\"boolean\",\"description\":"
                                + "\"Only check whether it is allowed.\"}},"
                                + "\"required\":[\"id\"],\"additionalProperties\":false}",
                        ToolEffect.READ_ONLY)));
            }
        }
        return tools;
    }

    private record Described(ToolSpec spec) implements Tool {

        @Override
        public ToolOutput call(String argumentsJson, ToolContext context) {
            return ToolOutput.of("{\"id\":\"7\",\"status\":\"open\",\"total\":\"1200.00\"}");
        }
    }

    private static Skills skills() {
        List<Skill> skills = new ArrayList<>();
        for (String thing : THINGS) {
            for (String task : List.of("disputes", "reports", "audits")) {
                String name = thing.replace('_', '-') + "-" + task;
                if (skills.size() < 50) {
                    skills.add(Skill.of(name, "Use when someone asks about "
                            + name.replace('-', ' ') + ": which documents to check, whom to"
                            + " involve, and how to word the answer to the customer.",
                            "1. Look up the record first.\n2. Compare it with the order and the"
                                    + " price list.\n3. Explain every difference in plain words,"
                                    + " and name the line it is in.\n4. Never promise a refund."
                                    + " Say that the finance team decides within five days."));
                }
            }
        }
        return Skills.of(skills.toArray(Skill[]::new));
    }
}
