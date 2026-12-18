// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

import com.openai.client.OpenAIClient;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.SseException;
import com.openai.models.responses.ResponseCreateParams;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** One call to OpenAI: build the request, stream the response and convert the result. */
public final class OpenAiCall {

    private OpenAiCall() {}

    public static ChatResponse run(OpenAIClient client, Settings settings, ChatRequest request,
            Consumer<ChatDelta> onDelta) throws ModelException {
        ResponseCreateParams params;
        try {
            params = RequestBody.params(settings, request);
        } catch (IllegalArgumentException e) {
            throw new ModelException("Cannot send this request to OpenAI: " + e.getMessage(),
                    false, e);
        }
        try {
            return InterruptibleStream.run(() -> client.responses().createStreaming(params),
                    new ResponseReader(), onDelta);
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
                    isTemporary(e.statusCode()), e);
            case OpenAIServiceException e -> new ModelException(
                    "OpenAI returned " + e.statusCode() + ": " + e.getMessage(),
                    isTemporary(e.statusCode()), e);
            case OpenAIIoException e -> new ModelException("Could not reach OpenAI", true, e);
            case OpenAIException e ->
                    new ModelException("Could not read OpenAI's response", false, e);
            default -> new ModelException("OpenAI call failed: " + failure, false, failure);
        };
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }
}
