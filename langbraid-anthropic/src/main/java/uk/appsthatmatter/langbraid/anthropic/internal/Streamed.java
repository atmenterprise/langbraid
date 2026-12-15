package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.Message;

/**
 * A complete streamed response.
 *
 * @param iterations the usage of each attempt when a fallback model ran, or null. The SDK's
 *     accumulated message leaves it out.
 */
record Streamed(Message message, JsonValue iterations) {}
