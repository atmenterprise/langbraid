// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.core.ObjectMappers;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.SseException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** Decides which failures are worth retrying. */
final class Errors {

    /** Error types in a stream that mean the same request may succeed later. */
    private static final Set<String> TEMPORARY =
            Set.of("overloaded_error", "api_error", "rate_limit_error");

    private Errors() {}

    static ModelException toModelException(RuntimeException failure) {
        return switch (failure) {
            case SseException e -> new ModelException(
                    "Claude reported an error while streaming: " + e.getMessage(),
                    TEMPORARY.contains(errorType(e)), retryAfter(e), e);
            case AnthropicServiceException e -> new ModelException(
                    "Claude returned " + e.statusCode() + ": " + e.getMessage(),
                    isTemporary(e.statusCode()), retryAfter(e), e);
            case AnthropicIoException e -> new ModelException("Could not reach Claude", true, e);
            case IncompleteStreamException e -> new ModelException(e.getMessage(), true, e);
            case AnthropicException e ->
                    new ModelException("Could not read Claude's response", false, e);
            default -> new ModelException("Claude call failed: " + failure, false, failure);
        };
    }

    private static Duration retryAfter(AnthropicServiceException e) {
        return RetryAfter.in(e.headers()::values, Instant.now());
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }

    private static String errorType(SseException e) {
        JsonNode body = ObjectMappers.jsonMapper().valueToTree(e.body());
        return body.path("error").path("type").asText();
    }
}
