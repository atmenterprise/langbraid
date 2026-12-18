// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Everything sent to the model.
 *
 * <p>Within one run, {@code instructions} and {@code tools} must stay the same and
 * {@code messages} may only grow. Some providers reject reasoning content when anything before
 * it has changed.
 *
 * @param outputSchemaJson the JSON Schema the answer must follow, or null for plain text. Only
 *     set for models with {@link ModelInfo.Capability#STRUCTURED_OUTPUT}.
 */
public record ChatRequest(
        String instructions,
        List<Message> messages,
        List<ToolSpec> tools,
        String outputSchemaJson,
        int maxOutputTokens) {

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }
}
