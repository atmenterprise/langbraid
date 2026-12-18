// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.function.Consumer;

/** One model at one provider. Implementations block, and make a single attempt per call. */
public interface ChatModel {

    ModelInfo info();

    /**
     * Calls the model. Partial output goes to {@code onDelta} on the calling thread and is
     * provisional: only the returned response is authoritative.
     */
    ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException;
}
