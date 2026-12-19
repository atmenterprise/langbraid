// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import java.util.List;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** One call to Gemini: build the request, stream the response and convert the result. */
public final class GeminiCall {

    private GeminiCall() {}

    public static ChatResponse run(Client client, Settings settings, ChatRequest request,
            Consumer<ChatDelta> onDelta) throws ModelException {
        List<Content> contents;
        GenerateContentConfig config;
        try {
            contents = RequestBody.contents(request);
            config = RequestBody.config(settings, request);
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to Gemini: " + e.getMessage(),
                    false, e);
        }
        try {
            return InterruptibleStream.run(
                    () -> client.models.generateContentStream(settings.model(), contents, config),
                    new ResponseReader(settings.model(), request.messages().size()), onDelta);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted while waiting for Gemini", false, e);
        } catch (RuntimeException e) {
            throw toModelException(e);
        }
    }

    private static ModelException toModelException(RuntimeException failure) {
        return switch (failure) {
            case ApiException e -> new ModelException(
                    "Gemini returned " + e.code() + ": " + e.message(), isTemporary(e.code()), e);
            case GenAiIOException e -> new ModelException("Could not reach Gemini", true, e);
            case IncompleteStreamException e -> new ModelException(e.getMessage(), true, e);
            default -> new ModelException("Gemini call failed: " + failure, false, failure);
        };
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 429 || status >= 500;
    }
}
