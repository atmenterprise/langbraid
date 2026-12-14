package uk.appsthatmatter.langbraid.core;


import java.util.List;

/**
 * Everything sent to the model.
 *
 * <p>Within one run, {@code instructions} and {@code tools} must stay the same and
 * {@code messages} may only grow. Some providers reject reasoning content when anything before
 * it has changed.
 */
public record ChatRequest(
        String instructions, List<Message> messages, List<ToolSpec> tools, int maxOutputTokens) {

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }
}
