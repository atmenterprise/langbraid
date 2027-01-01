// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

import com.openai.client.OpenAIClient;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.SseException;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.inputtokens.InputTokenCountParams;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** One call to OpenAI: build the request, send it and convert the result. */
public final class OpenAiCall {

    private OpenAiCall() {}

    public static ChatResponse run(OpenAIClient client, Settings settings, ChatRequest request,
            Consumer<ChatDelta> onDelta) throws ModelException {
        ResponseCreateParams params = build(() -> RequestBody.params(settings, request));
        return send(() -> InterruptibleStream.run(
                () -> client.responses().createStreaming(params), new ResponseReader(), onDelta));
    }

    /**
     * Counts the input tokens of the request that {@link #run} would send. Empty if OpenAI won't
     * count a request with added tools, so that the caller can estimate instead.
     */
    public static OptionalLong countTokens(OpenAIClient client, Settings settings,
            ChatRequest request) throws ModelException {
        InputTokenCountParams params = build(() -> RequestBody.countParams(settings, request));
        try {
            return OptionalLong.of(send(() -> InterruptibleCall.run(
                    () -> client.responses().inputTokens().count(params).inputTokensOrThrow())));
        } catch (ModelException e) {
            if (!request.toolAdditions().isEmpty() && isRejected(e)) {
                return OptionalLong.empty();
            }
            throw e;
        }
    }

    private static boolean isRejected(ModelException e) {
        return e.getCause() instanceof OpenAIServiceException service
                && (service.statusCode() == 400 || service.statusCode() == 422);
    }

    /** Something that waits for OpenAI. */
    private interface Waiting<T> {
        T get() throws InterruptedException, ModelException;
    }

    private static <T> T build(Supplier<T> params) throws ModelException {
        try {
            return params.get();
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to OpenAI: " + e.getMessage(),
                    false, e);
        }
    }

    private static <T> T send(Waiting<T> call) throws ModelException {
        try {
            return call.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for OpenAI", false, e);
        } catch (RuntimeException e) {
            throw toModelException(e);
        }
    }

    private static ModelException toModelException(RuntimeException failure) {
        return switch (failure) {
            case SseException e -> new ModelException(
                    "OpenAI reported an error while streaming: " + e.getMessage(),
                    isTemporary(e.statusCode()), retryAfter(e), e);
            case OpenAIServiceException e -> new ModelException(
                    "OpenAI returned " + e.statusCode() + ": " + e.getMessage(),
                    isTemporary(e.statusCode()), retryAfter(e), e);
            case OpenAIIoException e -> new ModelException("Could not reach OpenAI", true, e);
            case OpenAIException e ->
                    new ModelException("Could not read OpenAI's response", false, e);
            default -> new ModelException("OpenAI call failed: " + failure, false, failure);
        };
    }

    private static Duration retryAfter(OpenAIServiceException e) {
        return e.headers()
                .map(headers -> RetryAfter.in(headers::values, Instant.now()))
                .orElse(null);
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }
}
