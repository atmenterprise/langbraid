// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;

/**
 * A model that gives prepared replies in order and remembers every request it received.
 *
 * <pre>{@code
 * ScriptedModel model = ScriptedModel.of(
 *         ScriptedReply.toolCalls(ScriptedReply.toolCall("1", "search", "{}")),
 *         ScriptedReply.text("The answer"));
 * }</pre>
 */
public final class ScriptedModel implements ChatModel {

    static final String MODEL_NAME = "scripted";

    private final ModelInfo info;
    private final List<ScriptedReply> replies;
    private final boolean byTurn;
    private final List<ChatRequest> requests = new ArrayList<>();

    private ScriptedModel(
            Set<ModelInfo.Capability> capabilities, List<ScriptedReply> replies, boolean byTurn) {
        this(new ModelInfo("test", MODEL_NAME, capabilities), replies, byTurn);
    }

    private ScriptedModel(ModelInfo info, List<ScriptedReply> replies, boolean byTurn) {
        this.info = info;
        this.replies = List.copyOf(replies);
        this.byTurn = byTurn;
    }

    /** Creates a model with every capability. */
    public static ScriptedModel of(ScriptedReply... replies) {
        return new ScriptedModel(Set.of(ModelInfo.Capability.values()), List.of(replies), false);
    }

    /**
     * Creates a model that chooses each reply by how many answers the conversation already has,
     * instead of by how often it was called. A resumed run gets the same reply that its earlier
     * attempt would have got.
     */
    public static ScriptedModel byTurn(ScriptedReply... replies) {
        return new ScriptedModel(Set.of(ModelInfo.Capability.values()), List.of(replies), true);
    }

    /** Creates a model with the same replies, limited to these capabilities. */
    public ScriptedModel withCapabilities(ModelInfo.Capability... capabilities) {
        return new ScriptedModel(
                new ModelInfo(info.provider(), info.model(), Set.of(capabilities),
                        info.contextWindow()),
                replies, byTurn);
    }

    /** Creates a model with the same replies and this context window, in tokens. */
    public ScriptedModel withContextWindow(long tokens) {
        return new ScriptedModel(info.withContextWindow(tokens), replies, byTurn);
    }

    /**
     * Creates a model with the same replies under another name, for example to tell a fallback
     * model from the first. Its responses carry the new model name.
     */
    public ScriptedModel withName(String provider, String model) {
        return new ScriptedModel(
                new ModelInfo(provider, model, info.capabilities(), info.contextWindow()),
                replies, byTurn);
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    /** @throws IllegalStateException if there are no replies left */
    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        ChatResponse response = nextReply(request).respond(request, onDelta);
        return response.model().equals(info.model())
                ? response
                : new ChatResponse(
                        response.message(), response.stopReason(), response.usage(), info.model());
    }

    /** Every request so far, oldest first. */
    public synchronized List<ChatRequest> requests() {
        return List.copyOf(requests);
    }

    private synchronized ScriptedReply nextReply(ChatRequest request) {
        requests.add(request);
        int index = byTurn
                ? (int) request.messages().stream()
                        .filter(message -> message.role() == Message.Role.ASSISTANT)
                        .count()
                : requests.size() - 1;
        if (index >= replies.size()) {
            throw new IllegalStateException("The script has " + replies.size()
                    + " replies, but the model was asked for reply " + (index + 1));
        }
        return replies.get(index);
    }
}
