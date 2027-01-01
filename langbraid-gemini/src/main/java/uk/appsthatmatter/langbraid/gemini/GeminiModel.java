// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini;

import com.google.genai.Client;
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
import uk.appsthatmatter.langbraid.gemini.internal.GeminiCall;
import uk.appsthatmatter.langbraid.gemini.internal.Settings;

/**
 * A Gemini model, called through the official Google Gen AI Java SDK.
 *
 * <pre>{@code
 * ChatModel model = GeminiModel.builder("gemini-3-pro-preview").thinkingLevel(ThinkingLevel.HIGH).build();
 * }</pre>
 *
 * <p>By default it uses {@code GEMINI_API_KEY} or {@code GOOGLE_API_KEY}, or Vertex AI when the
 * {@code GOOGLE_GENAI_USE_VERTEXAI} variables are set. The SDK makes one attempt per call,
 * because LangBraid retries and records each attempt.
 *
 * <p>Gemini attaches thought signatures to its parts. They are kept and sent back unchanged,
 * which Gemini requires for tool calls on models that think.
 */
public final class GeminiModel implements ChatModel {

    /** The provider name in run records and in {@code ProviderData}. */
    public static final String PROVIDER = Settings.PROVIDER;

    /** How much the model thinks before answering. More is slower and costs more. */
    public enum ThinkingLevel { MINIMAL, LOW, MEDIUM, HIGH }

    private final Client client;
    private final Settings settings;
    private final Long contextWindow;

    private GeminiModel(Client client, Settings settings, Long contextWindow) {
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
                Set.of(ModelInfo.Capability.TOOLS, ModelInfo.Capability.STRUCTURED_OUTPUT),
                contextWindow);
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return GeminiCall.run(client, settings, request, onDelta);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Vertex AI counts every request. The Gemini Developer API counts only messages, so there
     * the count is empty for a request with instructions, tools or an output schema.
     */
    @Override
    public OptionalLong countTokens(ChatRequest request) throws ModelException {
        return GeminiCall.countTokens(client, settings, request);
    }

    /** Configures a {@link GeminiModel}. */
    public static final class Builder {

        private final String model;
        private Client client;
        private boolean thoughts = true;
        private ThinkingLevel thinkingLevel;
        private Double temperature;
        private Long contextWindow;

        private Builder(String model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /**
         * Uses this client instead of one configured from the environment, for example for
         * Vertex AI or another base URL. Each request turns its retries off.
         */
        public Builder client(Client value) {
            client = Objects.requireNonNull(value, "client");
            return this;
        }

        /**
         * Whether summaries of the model's thinking are returned, so that they can be streamed
         * and recorded. On by default.
         */
        public Builder thoughts(boolean value) {
            thoughts = value;
            return this;
        }

        /** Unset by default, which leaves the level to the model. */
        public Builder thinkingLevel(ThinkingLevel value) {
            thinkingLevel = Objects.requireNonNull(value, "thinkingLevel");
            return this;
        }

        /** Google recommends the default for Gemini 3 models. */
        public Builder temperature(double value) {
            temperature = value;
            return this;
        }

        /**
         * The model's context window in tokens, reported by {@link ModelInfo#contextWindow()}.
         * Unset by default, which means unknown.
         */
        public Builder contextWindow(long tokens) {
            if (tokens < 1) {
                throw new IllegalArgumentException("contextWindow must be positive");
            }
            contextWindow = tokens;
            return this;
        }

        public GeminiModel build() {
            Client configured = client == null ? new Client() : client;
            return new GeminiModel(configured, new Settings(model, thoughts,
                    thinkingLevel == null ? null : thinkingLevel.name(), temperature),
                    contextWindow);
        }
    }
}
