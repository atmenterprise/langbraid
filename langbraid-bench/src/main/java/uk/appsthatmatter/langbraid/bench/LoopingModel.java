// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * A scripted model that calls one tool after another, then answers. It answers at once and
 * without a network. It chooses each reply from the conversation alone, so many runs can share it,
 * and unlike {@code ScriptedModel} it doesn't keep the requests, which would fill the memory.
 *
 * @param toolNames the tool to call in each reply before the answer
 */
record LoopingModel(List<String> toolNames) implements ChatModel {

    static final String ANSWER = "Done";

    private static final ModelInfo INFO =
            new ModelInfo("bench", "looping", Set.of(ModelInfo.Capability.values()));
    private static final Usage USAGE = new Usage(10, 5);

    @Override
    public ModelInfo info() {
        return INFO;
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) {
        int replies = (int) request.messages().stream()
                .filter(message -> message.role() == Message.Role.ASSISTANT)
                .count();
        if (replies < toolNames.size()) {
            return reply(StopReason.TOOL_CALLS,
                    new Part.ToolCall("call-" + replies, toolNames.get(replies), "{}", null));
        }
        return reply(StopReason.COMPLETE, new Part.Text(ANSWER));
    }

    private static ChatResponse reply(StopReason reason, Part part) {
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, List.of(part)), reason, USAGE, INFO.model());
    }
}
