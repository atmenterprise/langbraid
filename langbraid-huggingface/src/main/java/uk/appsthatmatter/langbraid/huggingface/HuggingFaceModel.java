// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.huggingface.internal.RouterClient;
import uk.appsthatmatter.langbraid.huggingface.internal.Settings;

/**
 * A model on Hugging Face Inference Providers, called through the router's OpenAI-compatible
 * API.
 *
 * <pre>{@code
 * ChatModel model = HuggingFaceModel.builder("openai/gpt-oss-120b").provider("fastest").build();
 * }</pre>
 *
 * <p>By default it uses the token in {@code HF_TOKEN}. Not every model or provider supports
 * tools or structured output. Both are reported as supported unless you turn them off, so
 * check the model's page and say what it can't do. An agent with tools then fails when it is
 * built, instead of during a run, and typed output is asked for through a tool call instead of
 * a JSON Schema. The router can't count tokens before a call.
 */
public final class HuggingFaceModel implements ChatModel {

    /** The provider name in run records. */
    public static final String PROVIDER = Settings.PROVIDER;

    private final RouterClient client;
    private final String model;
    private final Set<ModelInfo.Capability> capabilities;
    private final Long contextWindow;

    private HuggingFaceModel(RouterClient client, String model,
            Set<ModelInfo.Capability> capabilities, Long contextWindow) {
        this.client = client;
        this.model = model;
        this.capabilities = capabilities;
        this.contextWindow = contextWindow;
    }

    public static Builder builder(String model) {
        return new Builder(model);
    }

    @Override
    public ModelInfo info() {
        return new ModelInfo(PROVIDER, model, capabilities, contextWindow);
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        return client.chat(request, onDelta);
    }

    /** Configures a {@link HuggingFaceModel}. */
    public static final class Builder {

        private final String model;
        private String provider;
        private URI baseUrl = URI.create("https://router.huggingface.co/v1");
        private HttpClient http;
        private String token = System.getenv("HF_TOKEN");
        private boolean tools = true;
        private boolean structuredOutput = true;
        private Double temperature;
        private Integer seed;
        private Long contextWindow;

        private Builder(String model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /**
         * Which inference provider serves the model, such as {@code cerebras} or
         * {@code together}, or a policy: {@code fastest}, {@code cheapest} or
         * {@code preferred}. Unset by default, which lets Hugging Face choose.
         */
        public Builder provider(String value) {
            if (value.isBlank() || value.contains(":")) {
                throw new IllegalArgumentException("Invalid provider: " + value);
            }
            provider = value;
            return this;
        }

        /** The default is {@code https://router.huggingface.co/v1}. */
        public Builder baseUrl(URI value) {
            baseUrl = Objects.requireNonNull(value, "baseUrl");
            return this;
        }

        public Builder httpClient(HttpClient value) {
            http = Objects.requireNonNull(value, "httpClient");
            return this;
        }

        /** The default is the value of {@code HF_TOKEN}. */
        public Builder token(String value) {
            token = Objects.requireNonNull(value, "token");
            return this;
        }

        /** Whether the model can call tools. On by default. */
        public Builder tools(boolean value) {
            tools = value;
            return this;
        }

        /** Whether the model can follow a JSON Schema. On by default. */
        public Builder structuredOutput(boolean value) {
            structuredOutput = value;
            return this;
        }

        public Builder temperature(double value) {
            temperature = value;
            return this;
        }

        /** Makes answers repeatable, with a temperature of 0, for providers that support it. */
        public Builder seed(int value) {
            seed = value;
            return this;
        }

        /**
         * The model's context window in tokens, reported by {@link ModelInfo#contextWindow()}.
         * It can differ between the providers of one model. Unset by default, which means
         * unknown.
         */
        public Builder contextWindow(long tokens) {
            if (tokens < 1) {
                throw new IllegalArgumentException("contextWindow must be positive");
            }
            contextWindow = tokens;
            return this;
        }

        public HuggingFaceModel build() {
            String routed = provider == null ? model : model + ":" + provider;
            Set<ModelInfo.Capability> capabilities = EnumSet.noneOf(ModelInfo.Capability.class);
            if (tools) {
                capabilities.add(ModelInfo.Capability.TOOLS);
            }
            if (structuredOutput) {
                capabilities.add(ModelInfo.Capability.STRUCTURED_OUTPUT);
            }
            RouterClient client = new RouterClient(
                    http == null ? HttpClient.newHttpClient() : http, baseUrl, token,
                    new Settings(routed, temperature, seed));
            return new HuggingFaceModel(client, routed, capabilities, contextWindow);
        }
    }
}
