// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.anthropic.internal.ClaudeCall;
import uk.appsthatmatter.langbraid.anthropic.internal.RequestSettings;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;

/**
 * A Claude model, called through the official Anthropic Java SDK.
 *
 * <pre>{@code
 * ChatModel model = ClaudeModel.builder("claude-opus-5-5").effort(Effort.HIGH).build();
 * }</pre>
 *
 * <p>By default it uses credentials from {@code ant auth login} or {@code ANTHROPIC_API_KEY}. The
 * SDK never retries, because LangBraid does, and records each attempt.
 */
public final class ClaudeModel implements ChatModel {

    /** The provider name in run records and in {@code ProviderData}. */
    public static final String PROVIDER = RequestSettings.PROVIDER;

    /** How much the model thinks before answering. More is slower and costs more. */
    public enum Effort { LOW, MEDIUM, HIGH, XHIGH, MAX }

    /** Whether reasoning is returned as a readable summary or left empty. */
    public enum Reasoning { SUMMARIZED, OMITTED }

    private final AnthropicClient client;
    private final RequestSettings settings;
    private final Long contextWindow;

    private ClaudeModel(AnthropicClient client, RequestSettings settings, Long contextWindow) {
        this.client = client;
        this.settings = settings;
        this.contextWindow = contextWindow;
    }

    public static Builder builder(String model) {
        return new Builder(model);
    }

    @Override
    public ModelInfo info() {
        return new ModelInfo(PROVIDER, settings.model(),
                settings.toolAdditions()
                        ? Set.of(ModelInfo.Capability.TOOLS,
                                ModelInfo.Capability.STRUCTURED_OUTPUT,
                                ModelInfo.Capability.TOOL_ADDITIONS)
                        : Set.of(ModelInfo.Capability.TOOLS,
                                ModelInfo.Capability.STRUCTURED_OUTPUT),
                contextWindow);
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return ClaudeCall.run(client, settings, request, onDelta);
    }

    /**
     * Asks Anthropic to count the tokens, which is free but has its own rate limit. The count is
     * for this model, even if a fallback model would answer. Empty if Anthropic won't count a
     * request with added tools.
     */
    @Override
    public OptionalLong countTokens(ChatRequest request) throws ModelException {
        return ClaudeCall.countTokens(client, settings, request);
    }

    /** Configures a {@link ClaudeModel}. */
    public static final class Builder {

        private final String model;
        private AnthropicClient client;
        private Effort effort = Effort.HIGH;
        private Reasoning reasoning = Reasoning.SUMMARIZED;
        private boolean promptCaching = true;
        private boolean refusalFallback = true;
        private boolean toolAdditions;
        private Long contextWindow;

        private Builder(String model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /**
         * Uses this client instead of one configured from the environment. Its retries are turned
         * off, because LangBraid retries.
         */
        public Builder client(AnthropicClient value) {
            client = Objects.requireNonNull(value, "client");
            return this;
        }

        /** The default is HIGH, which suits agents. Some models default to less. */
        public Builder effort(Effort value) {
            effort = Objects.requireNonNull(value, "effort");
            return this;
        }

        /** The default is SUMMARIZED, so that reasoning can be streamed and recorded. */
        public Builder reasoning(Reasoning value) {
            reasoning = Objects.requireNonNull(value, "reasoning");
            return this;
        }

        /**
         * Whether to cache the conversation so far between calls. On by default: a run only
         * adds to its conversation, so each call can reuse the previous one's cache.
         */
        public Builder promptCaching(boolean value) {
            promptCaching = value;
            return this;
        }

        /**
         * Whether a request that the model declines on policy grounds is passed to a fallback
         * model chosen by Anthropic. On by default for models that support it; the response
         * names the model that answered.
         */
        public Builder refusalFallback(boolean value) {
            refusalFallback = value;
            return this;
        }

        /**
         * Whether the model accepts tools added during a conversation. Off by default: this is a
         * beta feature of Anthropic's, and LangBraid follows its documentation but has not been
         * confirmed against the live API. While it is off, a run that gains tools starts a new
         * segment: a new conversation with the new tools, without the earlier reasoning and
         * prompt cache. A run resumed with a changed agent always does.
         *
         * <p>When it is on, added tools are sent in a system message at their place in the
         * conversation, so the reasoning and cache before them stay valid. If the agent had no
         * tools before, the first addition still misses the cache once. Requests without added
         * tools don't change.
         *
         * <p>Anthropic documents it for Claude Fable 5, 5.1 and 5.2, Mythos 5, 5.1 and 5.2, Opus
         * 4.8, 5, 5.5 and 5.6, Sonnet 5.5 and 5.6, and Haiku 5.5, but not on Amazon Bedrock or
         * through Google's own Claude service. Other models reject requests with added tools. For
         * Claude Sonnet 5.5, {@link #refusalFallback} doesn't apply to requests with added tools,
         * because its fallback model doesn't accept them.
         */
        public Builder toolAdditions(boolean value) {
            toolAdditions = value;
            return this;
        }

        /**
         * The most tokens a call to this model can hold, input and output together. Unset by
         * default, which means unknown: LangBraid doesn't know the windows of models.
         */
        public Builder contextWindow(long tokens) {
            if (tokens < 1) {
                throw new IllegalArgumentException("The context window must be positive");
            }
            contextWindow = tokens;
            return this;
        }

        public ClaudeModel build() {
            AnthropicClient configured = client == null
                    ? AnthropicOkHttpClient.builder().fromEnv().build()
                    : client;
            return new ClaudeModel(
                    configured.withOptions(options -> options.maxRetries(0)),
                    new RequestSettings(model, effort.name(), reasoning == Reasoning.SUMMARIZED,
                            promptCaching, refusalFallback && RequestSettings.hasFallback(model),
                            toolAdditions,
                            configured.options().headers().values("anthropic-beta")),
                    contextWindow);
        }
    }
}
