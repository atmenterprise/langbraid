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
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Writes instructions, tools and messages in the run record format. */
final class ConversationWriter {

    private final ValueCapture values;

    ConversationWriter(ValueCapture values) {
        this.values = values;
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
                    .set("content", values.text(
                            Redaction.Field.TOOL_RESULT, result.toolName(), result.content()));
            case Part.Opaque opaque ->
                    json.put("type", "opaque").put("provider", opaque.providerData().provider());
        }
        return json;
    }

    static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
