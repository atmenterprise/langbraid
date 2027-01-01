// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;

/** Turns messages into ones that any model can be sent, wherever they are in a conversation. */
final class NeutralMessages {

    private NeutralMessages() {}

    /** Whether a provider could reject it, because it has neither text nor a tool call. */
    static boolean saysNothing(Message message) {
        return message.role() == Message.Role.ASSISTANT
                && message.toolCalls().isEmpty() && message.text().isBlank();
    }

    /**
     * Leaves out what only the provider understands. That includes the provider's own form of
     * text and tool calls, which can refer to the reasoning or carry its signature. Text on its
     * own is left out if it is blank, because another provider can reject it.
     */
    static Message withoutReasoning(Message message) {
        if (message.role() == Message.Role.USER) {
            return message;
        }
        List<Part> parts = new ArrayList<>();
        // Joined, so that a blank part between two others still separates them.
        StringBuilder text = new StringBuilder();
        for (Part part : message.parts()) {
            switch (part) {
                case Part.Text more -> text.append(more.text());
                case Part.ToolCall call -> {
                    addText(parts, text);
                    parts.add(new Part.ToolCall(
                            call.id(), call.name(), call.argumentsJson(), null));
                }
                case Part.ToolResult result -> parts.add(result);
                case Part.Reasoning reasoning -> { }
                case Part.Opaque opaque -> { }
            }
        }
        addText(parts, text);
        return new Message(message.role(), parts);
    }

    private static void addText(List<Part> parts, StringBuilder text) {
        if (!text.toString().isBlank()) {
            parts.add(new Part.Text(text.toString()));
        }
        text.setLength(0);
    }
}
