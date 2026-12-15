package uk.appsthatmatter.langbraid.test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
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
    private final List<ChatRequest> requests = new ArrayList<>();

    private ScriptedModel(Set<ModelInfo.Capability> capabilities, List<ScriptedReply> replies) {
        this.info = new ModelInfo("test", MODEL_NAME, capabilities);
        this.replies = List.copyOf(replies);
    }

    /** Creates a model with every capability. */
    public static ScriptedModel of(ScriptedReply... replies) {
        return new ScriptedModel(Set.of(ModelInfo.Capability.values()), List.of(replies));
    }

    /** Creates a model with the same replies, limited to these capabilities. */
    public ScriptedModel withCapabilities(ModelInfo.Capability... capabilities) {
        return new ScriptedModel(Set.of(capabilities), replies);
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    /** @throws IllegalStateException if there are no replies left */
    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return nextReply(request).respond(request, onDelta);
    }

    /** Every request so far, oldest first. */
    public synchronized List<ChatRequest> requests() {
        return List.copyOf(requests);
    }

    private synchronized ScriptedReply nextReply(ChatRequest request) {
        requests.add(request);
        if (requests.size() > replies.size()) {
            throw new IllegalStateException(
                    "The script has " + replies.size() + " replies, but the model was called again");
        }
        return replies.get(requests.size() - 1);
    }
}
