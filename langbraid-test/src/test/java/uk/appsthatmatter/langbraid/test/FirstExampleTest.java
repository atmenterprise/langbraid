// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** The first example in docs/design/PLAN.md, run offline. */
class FirstExampleTest {

    record SearchInput(String query) {}

    record Note(String title, String body) {}

    private static final String SEARCH_SCHEMA = """
            {"type":"object","properties":{"query":{"type":"string"}},\
            "required":["query"],"additionalProperties":false}""";
    private static final String NOTE_SCHEMA = """
            {"type":"object","properties":{"title":{"type":"string"},\
            "body":{"type":"string"}},"required":["title","body"],\
            "additionalProperties":false}""";
    private static final String INSTRUCTIONS = "Answer only from the documents you find.";
    private static final String QUESTION = "How does archiving work?";

    private final Part.ToolCall searchCall =
            toolCall("1", "search_docs", "{\"query\":\"archiving\"}");
    private final ScriptedModel model = ScriptedModel.of(
            toolCalls(searchCall),
            text("{\"title\":\"Archiving\",", "\"body\":\"Files move after 30 days.\"}"));

    private final Tool search = Tools.of("search_docs", "Search the local documents",
            SearchInput.class, ToolEffect.READ_ONLY, (in, ctx) -> search(in.query()));
    private final Agent<Note> researcher = Agent.builder("researcher")
            .model(model)
            .instructions(INSTRUCTIONS)
            .tools(search)
            .output(Note.class)
            .build();

    private static String search(String query) {
        return query + ": files move after 30 days";
    }

    @Test
    void returnsATypedAnswer() {
        assertEquals(
                new Note("Archiving", "Files move after 30 days."), researcher.call(QUESTION));
    }

    @Test
    void sendsExactlyTheseRequests() {
        researcher.call(QUESTION);

        List<ToolSpec> tools = List.of(new ToolSpec("search_docs", "Search the local documents",
                SEARCH_SCHEMA, ToolEffect.READ_ONLY));
        Message question = Message.user(QUESTION);
        Message call = new Message(Message.Role.ASSISTANT, List.of(searchCall));
        Message result = new Message(Message.Role.TOOL, List.of(new Part.ToolResult(
                "1", "search_docs", "archiving: files move after 30 days", false)));
        assertEquals(
                List.of(
                        new ChatRequest(
                                INSTRUCTIONS, List.of(question), tools, NOTE_SCHEMA, 16_000),
                        new ChatRequest(INSTRUCTIONS,
                                List.of(question, call, result), tools, NOTE_SCHEMA, 16_000)),
                model.requests());
    }
}
