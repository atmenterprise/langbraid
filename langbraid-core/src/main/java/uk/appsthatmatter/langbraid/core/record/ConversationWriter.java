// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Writes instructions, tools and messages in the run record format. */
final class ConversationWriter {

    private final ValueCapture values;
    private final ResultTools resultTools;

    ConversationWriter(ValueCapture values, ResultTools resultTools) {
        this.values = values;
        this.resultTools = resultTools;
    }

    ObjectNode write(String instructions, List<ToolSpec> tools, List<Message> messages) {
        ObjectNode conversation = Json.object();
        conversation.set("instructions",
                values.text(Redaction.Field.INSTRUCTIONS, null, instructions));
        ArrayNode toolList = conversation.putArray("tools");
        tools.forEach(tool -> toolList.add(tool(tool)));
        ArrayNode messageList = conversation.putArray("messages");
        messages.forEach(message -> messageList.add(message(message)));
        return conversation;
    }

    /** The conversation a request sent, with any tools added during it. */
    ObjectNode write(ChatRequest request) {
        ObjectNode conversation = new ConversationWriter(values, resultTools.in(request))
                .write(request.instructions(), request.tools(), request.messages());
        if (!request.toolAdditions().isEmpty()) {
            ArrayNode additions = conversation.putArray("toolAdditions");
            for (ToolAddition addition : request.toolAdditions()) {
                ArrayNode tools = additions.addObject()
                        .put("afterMessage", addition.afterMessage())
                        .putArray("tools");
                addition.tools().forEach(tool -> tools.add(tool(tool)));
            }
        }
        return conversation;
    }

    private static ObjectNode tool(ToolSpec tool) {
        ObjectNode json = Json.object()
                .put("name", tool.name())
                .put("description", tool.description())
                .put("effect", lowerCase(tool.effect()));
        json.set("inputSchema", Json.parse(tool.inputSchemaJson()));
        return json;
    }

    private ObjectNode message(Message message) {
        ObjectNode json = Json.object().put("role", lowerCase(message.role()));
        ArrayNode parts = json.putArray("parts");
        message.parts().forEach(part -> parts.add(part(part)));
        return json;
    }

    private ObjectNode part(Part part) {
        ObjectNode json = Json.object();
        switch (part) {
            case Part.Text text -> json.put("type", "text")
                    .set("text", values.text(Redaction.Field.MESSAGE_TEXT, null, text.text()));
            case Part.Reasoning reasoning -> json.put("type", "reasoning")
                    .set("text", reasoning.text().isEmpty()
                            ? ValueCapture.notRecorded("The provider gave no readable reasoning.")
                            : values.text(Redaction.Field.REASONING, null, reasoning.text()));
            case Part.ToolCall call -> json.put("type", "tool_call")
                    .put("toolCallId", call.id())
                    .put("name", call.name())
                    .set("arguments", values.json(
                            Redaction.Field.TOOL_ARGUMENTS, call.name(), call.argumentsJson()));
            case Part.ToolResult result -> json.put("type", "tool_result")
                    .put("toolCallId", result.callId())
                    .put("isError", result.error())
                    .set("content",
                            values.toolResult(resultTools.of(result), result.content()));
            case Part.Opaque opaque ->
                    json.put("type", "opaque").put("provider", opaque.providerData().provider());
        }
        return json;
    }

    static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
