// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.messages.MessageCreateParams;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** One call to Claude: build the request, stream the response and convert the result. */
public final class ClaudeCall {

    private ClaudeCall() {}

    public static ChatResponse run(AnthropicClient client, RequestSettings settings,
            ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException {
        MessageCreateParams params;
        try {
            params = RequestMapper.params(settings, request);
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to Claude: " + e.getMessage(),
                    false, e);
        }
        try {
            return ResponseMapper.response(InterruptibleStream.run(client, params, onDelta));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for Claude", false, e);
        } catch (RuntimeException e) {
            throw Errors.toModelException(e);
        }
    }
}
