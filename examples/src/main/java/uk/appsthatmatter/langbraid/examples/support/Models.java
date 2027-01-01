// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.support;

import java.net.URI;
import uk.appsthatmatter.langbraid.anthropic.ClaudeModel;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.gemini.GeminiModel;
import uk.appsthatmatter.langbraid.huggingface.HuggingFaceModel;
import uk.appsthatmatter.langbraid.ollama.OllamaModel;
import uk.appsthatmatter.langbraid.openai.OpenAiModel;

/**
 * Chooses the model from the command line: the provider ({@code claude}, {@code openai},
 * {@code gemini}, {@code ollama} or {@code huggingface}), optionally followed by a model.
 */
public final class Models {

    private Models() {}

    public static ChatModel fromArgs(String[] args) {
        String provider = args.length > 0 ? args[0] : "";
        return switch (provider) {
            case "claude" -> claude(model(args, "claude-opus-5-5"));
            case "openai" -> openAi(model(args, "gpt-5.2"));
            case "gemini" -> gemini(model(args, "gemini-3-flash-preview"));
            case "ollama" -> ollama(model(args, "qwen3:1.7b"));
            case "huggingface" -> huggingFace(model(args, "openai/gpt-oss-120b"));
            default -> throw new IllegalArgumentException("Give the provider: claude, openai,"
                    + " gemini, ollama or huggingface, optionally followed by a model");
        };
    }

    /** The model from the command line, or the scripted one, which needs no provider, if none is. */
    public static ChatModel fromArgsOr(String[] args, ChatModel scripted) {
        return args.length == 0 ? scripted : fromArgs(args);
    }

    public static ClaudeModel claude(String model) {
        return ClaudeModel.builder(model).build();
    }

    public static OpenAiModel openAi(String model) {
        return OpenAiModel.builder(model).build();
    }

    public static GeminiModel gemini(String model) {
        return GeminiModel.builder(model).build();
    }

    public static OllamaModel ollama(String model) {
        URI url = URI.create(System.getenv().getOrDefault("OLLAMA_URL", "http://localhost:11434"));
        return OllamaModel.builder(model).baseUrl(url).thinking(true).build();
    }

    public static HuggingFaceModel huggingFace(String model) {
        return HuggingFaceModel.builder(model).build();
    }

    private static String model(String[] args, String fallback) {
        return args.length > 1 ? args[1] : fallback;
    }
}
