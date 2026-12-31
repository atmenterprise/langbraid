// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Reads how long Gemini asked to wait.
 *
 * <p>The SDK's exceptions don't carry the response headers, so {@code Retry-After} can't be read.
 * Gemini also puts the delay in the error body, as a {@code google.rpc.RetryInfo} detail, and
 * the SDK adds each detail to the exception's message as a line of JSON.
 */
final class RetryInfo {

    private static final String TYPE = "type.googleapis.com/google.rpc.RetryInfo";
    private static final String DETAILS = "Details: ";
    /** A Protocol Buffers duration in JSON, such as {@code 34.07s}. */
    private static final Pattern DELAY = Pattern.compile("[0-9]{1,12}(\\.[0-9]{1,9})?s");

    private RetryInfo() {}

    /** Returns null if the message has no valid delay. */
    static Duration delay(String message) {
        if (message == null || !message.contains(TYPE)) {
            return null;
        }
        for (String line : message.split("\n")) {
            String detail = line.startsWith(DETAILS) ? line.substring(DETAILS.length()) : line;
            String delay = delayIn(detail);
            if (DELAY.matcher(delay).matches()) {
                return Duration.parse("PT" + delay);
            }
        }
        return null;
    }

    private static String delayIn(String detail) {
        if (!detail.startsWith("{")) {
            return "";
        }
        try {
            JsonNode json = RequestBody.read(detail);
            return json.path("@type").asText().equals(TYPE)
                    ? json.path("retryDelay").asText("") : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }
}
