// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.compaction;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/**
 * Asks the model for a summary, in as many parts as needed. The conversation is written as one
 * JSON object on each line. Quotes and line breaks are escaped there, so no text in it can look
 * like another entry or like the end of the record.
 */
final class SummarisingCompactor implements Compactor {

    /** A longer text is divided between lines, so that it can be divided between calls. */
    private static final int MAX_LINE_CHARACTERS = 4000;
    private static final int MIN_LINE_CHARACTERS = 100;
    /** Even if each character takes a few tokens, a line is only part of a call. */
    private static final int LINES_PER_CALL = 8;
    /** So much of a long input is enough to say what the conversation is about. */
    private static final int MAX_INPUT_CHARACTERS = 2000;

    @Override
    public String summarise(Compaction compaction) throws ModelException, InterruptedException {
        // A token is about three quarters of a word. Less is asked for, as models write more.
        String instructions = compaction.prompts().summaryInstructions(
                Math.max(1, compaction.maxSummaryTokens() / 2));
        int lineLength = Math.clamp(compaction.maxInputTokens() / LINES_PER_CALL,
                MIN_LINE_CHARACTERS, MAX_LINE_CHARACTERS);
        List<String> lines = new ArrayList<>();
        for (Message message : compaction.messages()) {
            write(lines, message, lineLength);
        }
        // It can be from a model with a larger window.
        String summary = compaction.previousSummary() == null
                ? null
                : shortened(compaction, compaction.previousSummary());
        int next = 0;
        while (next < lines.size()) {
            StringBuilder record = new StringBuilder(context(compaction, summary, lineLength));
            int first = next;
            long left = compaction.maxInputTokens() - compaction.estimateTokens(
                    instructions + compaction.prompts().summaryRequest(record.toString()));
            while (next < lines.size()) {
                // One more, because each estimate is rounded.
                left -= compaction.estimateTokens(lines.get(next)) + 1;
                if (left < 0) {
                    break;
                }
                record.append(lines.get(next++));
            }
            if (next == first) {
                // Not even one line fits beside the prompts.
                return null;
            }
            summary = compaction.ask(
                    instructions, compaction.prompts().summaryRequest(record.toString().strip()));
            if (summary.isBlank()) {
                return null;
            }
            summary = shortened(compaction, summary);
        }
        return summary;
    }

    /** The next part needs room beside it, however long the model made it. */
    private static String shortened(Compaction compaction, String summary) {
        String text = summary;
        while (compaction.estimateTokens(text) > compaction.maxSummaryTokens()) {
            text = start(text, text.length() * 9 / 10);
        }
        return text;
    }

    /** What the next part follows. */
    private static String context(Compaction compaction, String summary, int lineLength) {
        StringBuilder context = new StringBuilder();
        if (summary != null) {
            context.append(line(Json.object().put("summary_so_far", summary)));
        }
        String input = compaction.currentInput();
        if (input != null) {
            context.append(line(Json.object().put("current_user_message",
                    start(input, Math.min(lineLength, MAX_INPUT_CHARACTERS)))));
        }
        return context.toString();
    }

    private static void write(List<String> lines, Message message, int lineLength) {
        for (Part part : message.parts()) {
            switch (part) {
                case Part.Text text -> write(lines, Json.object()
                        .put("role", message.role() == Message.Role.USER ? "user" : "assistant"),
                        "text", text.text(), lineLength);
                case Part.ToolCall call -> write(lines, Json.object()
                        .put("role", "assistant").put("tool_called", call.name()),
                        "arguments", call.argumentsJson(), lineLength);
                case Part.ToolResult result -> write(lines, Json.object()
                        .put("role", "tool").put("tool", result.toolName()),
                        result.error() ? "error" : "result", result.content(), lineLength);
                case Part.Reasoning reasoning -> { }
                case Part.Opaque opaque -> { }
            }
        }
    }

    private static void write(
            List<String> lines, ObjectNode entry, String name, String text, int lineLength) {
        String rest = text;
        do {
            String part = start(rest, lineLength);
            rest = rest.substring(part.length());
            ObjectNode line = entry.deepCopy().put(name, part);
            lines.add(line(rest.isEmpty() ? line : line.put("continues", true)));
        } while (!rest.isEmpty());
    }

    private static String line(ObjectNode entry) {
        return Json.write(entry) + "\n";
    }

    /** The first characters of a text, without splitting one in two. */
    private static String start(String text, int length) {
        if (text.length() <= length) {
            return text;
        }
        return text.substring(0, length > 1 && Character.isSurrogatePair(
                text.charAt(length - 1), text.charAt(length)) ? length - 1 : length);
    }
}
