// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.Content;
import com.google.genai.types.CountTokensConfig;
import com.google.genai.types.GenerateContentConfig;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** The calls to Gemini: build the request, send it and convert the result. */
public final class GeminiCall {

    private GeminiCall() {}

    public static ChatResponse run(Client client, Settings settings, ChatRequest request,
            Consumer<ChatDelta> onDelta) throws ModelException {
        Body body = body(settings, request);
        try {
            return InterruptibleStream.run(
                    () -> client.models.generateContentStream(
                            settings.model(), body.contents(), body.config()),
                    new ResponseReader(settings.model(), ResponseReader.callNumber(request)), onDelta);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for Gemini", false, e);
        } catch (RuntimeException e) {
            throw toModelException(e);
        }
    }

    /** Counts the tokens of the request that {@link #run} would send, or returns empty. */
    public static OptionalLong countTokens(Client client, Settings settings, ChatRequest request)
            throws ModelException {
        if (!canCount(client, request)) {
            return OptionalLong.empty();
        }
        Body body = body(settings, request);
        CountTokensConfig config = RequestBody.countConfig(body.config());
        // On its own thread, because the SDK does not respond to interrupts.
        FutureTask<OptionalLong> count = new FutureTask<>(() -> client.models
                .countTokens(settings.model(), body.contents(), config).totalTokens()
                .map(OptionalLong::of).orElse(OptionalLong.empty()));
        Thread.ofVirtual().name("langbraid-gemini-count").start(count);
        try {
            return count.get();
        } catch (InterruptedException e) {
            count.cancel(true);
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for Gemini", false, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw toModelException(failure);
            }
            throw new ModelException("Gemini call failed: " + e.getCause(), false, e.getCause());
        }
    }

    /**
     * The SDK counts only messages for the Gemini Developer API. Leaving the rest out would give
     * a count that is too low.
     */
    private static boolean canCount(Client client, ChatRequest request) {
        if (!request.toolAdditions().isEmpty()) {
            return false;
        }
        return client.enterprise() || (request.instructions().isBlank()
                && request.tools().isEmpty() && request.outputSchemaJson() == null);
    }

    private record Body(List<Content> contents, GenerateContentConfig config) {}

    private static Body body(Settings settings, ChatRequest request) throws ModelException {
        try {
            return new Body(RequestBody.contents(settings, request), RequestBody.config(settings, request));
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to Gemini: " + e.getMessage(),
                    false, e);
        }
    }

    private static ModelException toModelException(RuntimeException failure) {
        return switch (failure) {
            case ApiException e -> new ModelException(
                    "Gemini returned " + e.code() + ": " + e.message(), isTemporary(e.code()),
                    RetryInfo.delay(e.message()), e);
            case GenAiIOException e -> new ModelException("Could not reach Gemini", true, e);
            case IncompleteStreamException e -> new ModelException(e.getMessage(), true, e);
            default -> new ModelException("Gemini call failed: " + failure, false, failure);
        };
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 429 || status >= 500;
    }
}
