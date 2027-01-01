// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.context;

import java.util.Collections;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/** Stands in for a model in {@link ContextExample}: reads a saved log on until it has an error. */
final class LogReader {

    private static final Pattern SAVED = Pattern.compile("saved with id (\\S+) and has");
    private static final Pattern ASKED = Pattern.compile("\"id\":\"([^\"]+)\"");
    private static final Pattern NEXT = Pattern.compile("offset (\\d+)\\.");
    private static final Pattern ERROR = Pattern.compile("ERROR (.+)");

    private LogReader() {}

    /** With the window that Ollama has unless it is set, so with a budget of about 5,300 tokens. */
    static ScriptedModel model() {
        ScriptedReply reply = (request, onDelta) -> next(request).respond(request, onDelta);
        return ScriptedModel.of(Collections.nCopies(40, reply).toArray(ScriptedReply[]::new))
                .withContextWindow(8192);
    }

    private static ScriptedReply next(ChatRequest request) {
        if (request.tools().isEmpty()) {
            return ScriptedReply.text("The log was read in order, and had no error so far.");
        }
        String id = null;
        String result = null;
        for (Message message : request.messages()) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolCall call && call.name().equals("read_result")) {
                    id = find(ASKED, call.argumentsJson());
                } else if (part instanceof Part.ToolResult value) {
                    result = value.content();
                }
            }
        }
        if (result == null) {
            return ScriptedReply.toolCalls(
                    ScriptedReply.toolCall("log", "read_log", "{\"service\":\"checkout\"}"));
        }
        String error = find(ERROR, result);
        if (error != null) {
            return ScriptedReply.text("The log says: " + error + ".");
        }
        String offset = find(NEXT, result);
        return ScriptedReply.toolCalls(ScriptedReply.toolCall("read-" + offset, "read_result",
                "{\"id\":\"%s\",\"offset\":%s}".formatted(
                        id == null ? find(SAVED, result) : id, offset)));
    }

    private static String find(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }
}
