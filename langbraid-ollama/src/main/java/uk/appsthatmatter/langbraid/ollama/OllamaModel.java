// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.ollama.internal.OllamaClient;
import uk.appsthatmatter.langbraid.ollama.internal.OllamaSettings;

/**
 * A model served by Ollama, called through its HTTP API.
 *
 * <pre>{@code
 * ChatModel model = OllamaModel.builder("qwen3:1.7b").thinking(true).build();
 * }</pre>
 *
 * <p>It reports support for tools and structured output. Structured output uses Ollama's
 * {@code format} field, which makes the model's answer follow the JSON Schema.
 *
 * <p>Every request asks Ollama to load the model with {@link Builder#contextSize}, so that is
 * the context window {@link #info()} reports, unless {@link Builder#contextWindow} is smaller.
 * Ollama can't count tokens before a call, and doesn't say how many it read from its cache.
 */
public final class OllamaModel implements ChatModel {

    /** The provider name in run records. */
    public static final String PROVIDER = "ollama";

    private final OllamaClient client;
    private final String model;
    private final long contextWindow;

    private OllamaModel(OllamaClient client, String model, long contextWindow) {
        this.client = client;
        this.model = model;
        this.contextWindow = contextWindow;
    }

    public static Builder builder(String model) {
        return new Builder(model);
    }

    @Override
    public ModelInfo info() {
        return new ModelInfo(PROVIDER, model,
                Set.of(ModelInfo.Capability.TOOLS, ModelInfo.Capability.STRUCTURED_OUTPUT),
                contextWindow);
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return client.chat(request, onDelta);
    }

    /** Configures an {@link OllamaModel}. */
    public static final class Builder {

        private static final int DEFAULT_CONTEXT_SIZE = 8192;

        private final String model;
        private URI baseUrl = URI.create("http://localhost:11434");
        private HttpClient http;
        private int contextSize = DEFAULT_CONTEXT_SIZE;
        private Long contextWindow;
        private Boolean thinking;
        private Double temperature;
        private Integer seed;

        private Builder(String model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /** The default is {@code http://localhost:11434}. */
        public Builder baseUrl(URI value) {
            baseUrl = Objects.requireNonNull(value, "baseUrl");
            return this;
        }

        public Builder httpClient(HttpClient value) {
            http = Objects.requireNonNull(value, "httpClient");
            return this;
        }

        /**
         * The context window in tokens. The default is 8,192. Ollama's own default is small
         * enough to cut off an agent's conversation without warning. It is sent with every
         * request, as {@code num_ctx}.
         */
        public Builder contextSize(int value) {
            contextSize = value;
            return this;
        }

        /**
         * The most tokens the model itself supports, if you know it. Ollama loads no more than
         * this, however large {@code contextSize} is, so the model reports the smaller of the
         * two as its context window. It isn't sent to Ollama. Unset by default, which reports
         * {@code contextSize}.
         */
        public Builder contextWindow(long tokens) {
            if (tokens < 1) {
                throw new IllegalArgumentException("contextWindow must be positive");
            }
            contextWindow = tokens;
            return this;
        }

        /**
         * Whether the model reasons before answering, for models that can. Unset by default,
         * which leaves the choice to the model.
         */
        public Builder thinking(boolean value) {
            thinking = value;
            return this;
        }

        public Builder temperature(double value) {
            temperature = value;
            return this;
        }

        /** Makes answers repeatable, together with a temperature of 0. */
        public Builder seed(int value) {
            seed = value;
            return this;
        }

        public OllamaModel build() {
            if (contextSize < 1) {
                throw new IllegalArgumentException("contextSize must be positive");
            }
            OllamaSettings settings =
                    new OllamaSettings(model, contextSize, thinking, temperature, seed);
            return new OllamaModel(new OllamaClient(
                    http == null ? HttpClient.newHttpClient() : http, baseUrl, settings), model,
                    contextWindow == null ? contextSize : Math.min(contextSize, contextWindow));
        }
    }
}
