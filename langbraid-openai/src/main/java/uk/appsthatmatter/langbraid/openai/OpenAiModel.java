// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.openai.internal.OpenAiCall;
import uk.appsthatmatter.langbraid.openai.internal.Settings;

/**
 * An OpenAI model, called through the official OpenAI Java SDK and the Responses API.
 *
 * <pre>{@code
 * ChatModel model = OpenAiModel.builder("gpt-5.2").effort(Effort.HIGH).build();
 * }</pre>
 *
 * <p>By default it uses {@code OPENAI_API_KEY} and the other {@code OPENAI_*} variables. The SDK
 * never retries, because LangBraid does, and records each attempt.
 *
 * <p>Nothing is stored at OpenAI: every call sends the whole conversation, and the model's
 * reasoning is carried between calls as encrypted content that only OpenAI can read. Turn
 * {@link Builder#reasoning(boolean) reasoning} off for models that don't reason.
 */
public final class OpenAiModel implements ChatModel {

    /** The provider name in run records and in {@code ProviderData}. */
    public static final String PROVIDER = Settings.PROVIDER;

    /** How much the model reasons before answering. More is slower and costs more. */
    public enum Effort { NONE, MINIMAL, LOW, MEDIUM, HIGH, XHIGH }

    private final OpenAIClient client;
    private final Settings settings;
    private final Long contextWindow;

    private OpenAiModel(OpenAIClient client, Settings settings, Long contextWindow) {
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
        return OpenAiCall.run(client, settings, request, onDelta);
    }

    /** Asks OpenAI to count the tokens. Empty if it won't count a request with added tools. */
    @Override
    public OptionalLong countTokens(ChatRequest request) throws ModelException {
        return OpenAiCall.countTokens(client, settings, request);
    }

    /** Configures an {@link OpenAiModel}. */
    public static final class Builder {

        private final String model;
        private OpenAIClient client;
        private boolean reasoning = true;
        private Effort effort;
        private Double temperature;
        private boolean toolAdditions;
        private Long contextWindow;

        private Builder(String model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /**
         * Uses this client instead of one configured from the environment, for example to use
         * another base URL. Its retries are turned off, because LangBraid retries.
         */
        public Builder client(OpenAIClient value) {
            client = Objects.requireNonNull(value, "client");
            return this;
        }

        /**
         * Whether the model reasons. On by default: reasoning summaries are streamed and
         * recorded, and the encrypted reasoning is sent back on later calls. Turn it off for
         * models without reasoning, which reject these settings.
         */
        public Builder reasoning(boolean value) {
            reasoning = value;
            return this;
        }

        /** Unset by default, which leaves the effort to the model. */
        public Builder effort(Effort value) {
            effort = Objects.requireNonNull(value, "effort");
            return this;
        }

        /** Most reasoning models accept only their default temperature. */
        public Builder temperature(double value) {
            temperature = value;
            return this;
        }

        /**
         * Whether the model accepts tools added during a conversation. Off by default: LangBraid
         * follows OpenAI's documentation but has not been confirmed against the live API. While
         * it is off, a run that gains tools starts a new segment: a new conversation with the new
         * tools, without the earlier reasoning and prompt cache. A run resumed with a changed
         * agent always does.
         *
         * <p>When it is on, added tools are sent as an {@code additional_tools} item at their
         * place in the conversation, so that everything before them stays the same. Requests
         * without added tools don't change.
         *
         * <p>OpenAI doesn't say which models accept the item. It is part of the guide to tool
         * search, which needs {@code gpt-5.4} or later. Try it with your model first.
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

        public OpenAiModel build() {
            if (effort != null && !reasoning) {
                throw new IllegalStateException("An effort needs reasoning to be on");
            }
            OpenAIClient configured = client == null
                    ? OpenAIOkHttpClient.builder().fromEnv().build()
                    : client;
            return new OpenAiModel(configured.withOptions(options -> options.maxRetries(0)),
                    new Settings(model, reasoning,
                            effort == null ? null : effort.name().toLowerCase(Locale.ROOT),
                            temperature, toolAdditions),
                    contextWindow);
        }
    }
}
