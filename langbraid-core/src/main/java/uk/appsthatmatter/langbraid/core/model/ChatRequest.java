// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Everything sent to the model.
 *
 * <p>Within one run, {@code instructions} and {@code tools} must stay the same and
 * {@code messages} may only grow. Some providers reject reasoning content when anything before
 * it has changed. Tools that become available later go in {@code toolAdditions}, not in
 * {@code tools}.
 *
 * @param tools the tools available from the start
 * @param outputSchemaJson the JSON Schema the answer must follow, or null for plain text. Only
 *     set for models with {@link ModelInfo.Capability#STRUCTURED_OUTPUT}.
 * @param toolAdditions the tools added during the conversation, in order of their position in
 *     {@code messages}. The model may call the original tools and all of these. An addition
 *     keeps its position in later requests, and never comes between a tool call and its result.
 *     Only set for models with {@link ModelInfo.Capability#TOOL_ADDITIONS}.
 */
public record ChatRequest(
        String instructions,
        List<Message> messages,
        List<ToolSpec> tools,
        String outputSchemaJson,
        int maxOutputTokens,
        List<ToolAddition> toolAdditions) {

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
        // Journals from before 0.1.2 have none.
        toolAdditions = toolAdditions == null ? List.of() : List.copyOf(toolAdditions);
        if (!toolAdditions.isEmpty()) {
            checkAdditions(messages, tools, toolAdditions);
        }
    }

    /**
     * A request whose tools were all available from the start. To copy a request that may have
     * {@code toolAdditions}, use the other constructor, because this one leaves them out.
     */
    public ChatRequest(
            String instructions,
            List<Message> messages,
            List<ToolSpec> tools,
            String outputSchemaJson,
            int maxOutputTokens) {
        this(instructions, messages, tools, outputSchemaJson, maxOutputTokens, List.of());
    }

    private static void checkAdditions(
            List<Message> messages, List<ToolSpec> tools, List<ToolAddition> additions) {
        Set<String> names = new HashSet<>();
        tools.forEach(tool -> names.add(tool.name()));
        int position = 0;
        for (ToolAddition addition : additions) {
            if (addition.afterMessage() < position || addition.afterMessage() > messages.size()) {
                throw new IllegalArgumentException("Tools added after message "
                        + addition.afterMessage() + " are out of order or past the last message");
            }
            position = addition.afterMessage();
            for (ToolSpec tool : addition.tools()) {
                if (!names.add(tool.name())) {
                    throw new IllegalArgumentException(
                            "Tool " + tool.name() + " is already available");
                }
            }
        }
    }
}
