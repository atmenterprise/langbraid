// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.MessageCountTokensParams;
import com.anthropic.models.messages.MessageCreateParams;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** One call to Claude: build the request, send it and convert the result. */
public final class ClaudeCall {

    private ClaudeCall() {}

    public static ChatResponse run(AnthropicClient client, RequestSettings settings,
            ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException {
        MessageCreateParams params = build(() -> RequestMapper.params(settings, request));
        return send(() ->
                ResponseMapper.response(InterruptibleStream.run(client, params, onDelta)));
    }

    /**
     * Counts the input tokens of the request that {@link #run} would send. Empty if Claude won't
     * count a request with added tools, so that the caller can estimate instead.
     */
    public static OptionalLong countTokens(AnthropicClient client, RequestSettings settings,
            ChatRequest request) throws ModelException {
        MessageCountTokensParams params =
                build(() -> RequestMapper.countParams(settings, request));
        try {
            return OptionalLong.of(send(() -> InterruptibleCall.run(
                    () -> client.messages().countTokens(params).inputTokens())));
        } catch (ModelException e) {
            if (!request.toolAdditions().isEmpty() && isRejected(e)) {
                return OptionalLong.empty();
            }
            throw e;
        }
    }

    private static boolean isRejected(ModelException e) {
        return e.getCause() instanceof AnthropicServiceException service
                && (service.statusCode() == 400 || service.statusCode() == 422);
    }

    /** Something that waits for Claude. */
    private interface Waiting<T> {
        T get() throws InterruptedException;
    }

    private static <T> T build(Supplier<T> params) throws ModelException {
        try {
            return params.get();
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to Claude: " + e.getMessage(),
                    false, e);
        }
    }

    private static <T> T send(Waiting<T> call) throws ModelException {
        try {
            return call.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for Claude", false, e);
        } catch (RuntimeException e) {
            throw Errors.toModelException(e);
        }
    }
}
