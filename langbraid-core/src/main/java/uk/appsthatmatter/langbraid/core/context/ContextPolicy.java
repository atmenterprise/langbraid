// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.context;

/**
 * How much an agent may send to its model in one call, and what happens to large tool results.
 *
 * <pre>{@code
 * Agent.builder("support").model(model)
 *         .contextPolicy(ContextPolicy.defaults().withMaxInputTokens(50_000))
 *         .contentStore(new FileContentStore(Path.of("content")))
 *         .build();
 * }</pre>
 *
 * <p><b>The budget.</b> Without a policy, or with {@link #defaults()}, the budget comes from the
 * context window that the model reports: the window, less room for the answer and a tenth of the
 * window for safety. The room for the answer is the agent's {@code maxOutputTokens}. If that is
 * more than half of the window, it is a quarter of the window instead, because the default of
 * 16,000 is more than some local models hold in total. Set {@code maxOutputTokens} to what the
 * agent needs to make better use of a small window. If the model reports no window, there is no
 * budget. Models from Ollama always report one, so they always have a budget, as Ollama otherwise
 * drops the start of a long conversation without saying so.
 *
 * <p>Tokens are estimated from the length of the text and corrected by what the model reported for
 * the run's earlier calls. Near the budget the provider is asked to count them, if it can. It
 * isn't asked if the agent has model interceptors, because it would be sent what they might have
 * removed. What interceptors remove only counts as removed once the model has reported how many
 * tokens it really got.
 *
 * <p>What the model has already been sent is never changed. If the latest tool results don't fit,
 * they are shortened before they are sent. If the call still doesn't fit, the run ends with
 * {@link uk.appsthatmatter.langbraid.core.run.Limit#CONTEXT}. An agent with a compactor replaces
 * the older part of the conversation by a summary before it comes to that.
 *
 * <p><b>Large tool results.</b> If the agent has a content store, a result larger than
 * {@code maxResultBytes} is saved there. The model gets the first {@code previewBytes} of it, and
 * reads more with the tool {@value #READ_RESULT}. With a small budget both sizes are smaller, so
 * that one result can't fill it.
 *
 * <p>The policy is not part of the agent's definition, so changing it doesn't stop earlier runs
 * from resuming. Adding a content store does change the definition, because it adds a tool.
 *
 * @param maxInputTokens the budget, or null to take it from the model's context window
 * @param maxResultBytes the size in UTF-8 of the largest tool result to send in full, at least 1,024
 * @param previewBytes how much to send of a larger one, at most half of {@code maxResultBytes}
 * @param enabled whether there is a budget, and run records show how each call uses it
 */
public record ContextPolicy(
        Long maxInputTokens, int maxResultBytes, int previewBytes, boolean enabled) {

    /** The name of the tool that reads saved tool results. */
    public static final String READ_RESULT = "read_result";

    private static final int MIN_RESULT_BYTES = 1024;
    private static final ContextPolicy DEFAULTS =
            new ContextPolicy(null, 16 * 1024, 2 * 1024, true);

    public ContextPolicy {
        if (maxInputTokens != null && maxInputTokens < 1) {
            throw new IllegalArgumentException("maxInputTokens must be positive");
        }
        if (maxResultBytes < MIN_RESULT_BYTES) {
            throw new IllegalArgumentException(
                    "maxResultBytes must be at least " + MIN_RESULT_BYTES);
        }
        if (previewBytes < 1 || previewBytes > maxResultBytes / 2) {
            throw new IllegalArgumentException(
                    "previewBytes must be positive and at most half of maxResultBytes");
        }
    }

    /** A budget from the model's context window, results up to 16 KiB and previews of 2 KiB. */
    public static ContextPolicy defaults() {
        return DEFAULTS;
    }

    /**
     * No budget, even if the model reports its context window. Large results are still saved if the
     * agent has a content store.
     */
    public static ContextPolicy unlimited() {
        return new ContextPolicy(null, DEFAULTS.maxResultBytes, DEFAULTS.previewBytes, false);
    }

    /** Sets the most input tokens for one call. It replaces the budget from the window. */
    public ContextPolicy withMaxInputTokens(long value) {
        return new ContextPolicy(value, maxResultBytes, previewBytes, true);
    }

    /**
     * Sets which tool results are too large to send in full, and how much of those to send.
     *
     * @param maxBytes the largest result to send in full, at least 1,024
     * @param preview how many bytes to send of a larger one, at most half of {@code maxBytes}
     */
    public ContextPolicy withResultSize(int maxBytes, int preview) {
        return new ContextPolicy(maxInputTokens, maxBytes, preview, enabled);
    }
}
