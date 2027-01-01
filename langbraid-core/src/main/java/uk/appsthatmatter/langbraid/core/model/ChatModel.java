// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.OptionalLong;
import java.util.function.Consumer;

/** One model at one provider. Implementations block, and make a single attempt per call. */
public interface ChatModel {

    ModelInfo info();

    /**
     * Calls the model. Partial output goes to {@code onDelta} on the calling thread and is
     * provisional: only the returned response is authoritative.
     */
    ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException;

    /**
     * Counts the input tokens this request would use: its instructions, messages, tools and
     * output schema. The provider's count may itself be an estimate.
     *
     * <p>This can block, and may call the provider over the network, so call it only when an
     * estimate is not good enough. It doesn't call the model.
     *
     * @return the count, or empty if the provider can't count this request
     * @throws ModelException if the provider can count tokens but failed to
     */
    default OptionalLong countTokens(ChatRequest request) throws ModelException {
        return OptionalLong.empty();
    }
}
