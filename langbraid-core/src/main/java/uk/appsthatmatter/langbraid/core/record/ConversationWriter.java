// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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

    /**
     * The conversation that a request sent after an interceptor changed it, with any tools added
     * during it.
     *
     * @param summaryTools the tools whose content its summary can repeat, or null if it has none.
     *     The interceptor can have changed or moved the summary, so it could be in any text of a
     *     user message.
     */
    ObjectNode write(ChatRequest request, Set<String> summaryTools) {
        ResultTools tools = resultTools.in(request);
        if (summaryTools != null) {
            request.messages().stream()
                    .filter(message -> message.role() == Message.Role.USER)
                    .forEach(message -> addDerived(tools, message, summaryTools));
        }
        ObjectNode conversation = new ConversationWriter(values, tools)
                .write(request.instructions(), request.tools(), request.messages());
        addTools(conversation, request.toolAdditions());
        return conversation;
    }

    /** Adds the tools that were added during a conversation, if there are any. */
    static void addTools(ObjectNode conversation, List<ToolAddition> toolAdditions) {
        if (toolAdditions.isEmpty()) {
            return;
        }
        ArrayNode additions = conversation.putArray("toolAdditions");
        for (ToolAddition addition : toolAdditions) {
            additions.addObject()
                    .put("afterMessage", addition.afterMessage())
                    .set("tools", tools(addition.tools()));
        }
    }

    static ArrayNode tools(List<ToolSpec> tools) {
        ArrayNode list = Json.object().putArray("tools");
        tools.forEach(tool -> list.add(tool(tool)));
        return list;
    }

    /**
     * The request of a call that summarises the conversation.
     *
     * @param tools the tools whose content its text can repeat
     */
    ObjectNode writeDerived(ChatRequest request, Set<String> tools) {
        ResultTools derived = resultTools.in(request);
        request.messages().forEach(message -> addDerived(derived, message, tools));
        return new ConversationWriter(values, derived)
                .write(request.instructions(), request.tools(), request.messages());
    }

    private static void addDerived(ResultTools to, Message message, Set<String> tools) {
        for (Part part : message.parts()) {
            if (part instanceof Part.Text text) {
                to.summary(text.text(), List.copyOf(tools));
            }
        }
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
            case Part.Text text -> json.put("type", "text").set("text", text(text.text()));
            case Part.Reasoning reasoning -> json.put("type", "reasoning")
                    .set("text", reasoning.text().isEmpty()
                            ? ValueCapture.notRecorded("The provider gave no readable reasoning.")
                            : values.text(Redaction.Field.REASONING, null, reasoning.text()));
            case Part.ToolCall call -> json.put("type", "tool_call")
                    .put("toolCallId", call.id())
                    .put("name", call.name())
                    .set("arguments", values.arguments(
                            call.name(), resultTools.of(call), call.argumentsJson()));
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

    private ObjectNode text(String text) {
        Set<String> tools = resultTools.summarisedIn(text);
        return tools == null
                ? values.text(Redaction.Field.MESSAGE_TEXT, null, text)
                : values.derived(tools, text);
    }

    static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
