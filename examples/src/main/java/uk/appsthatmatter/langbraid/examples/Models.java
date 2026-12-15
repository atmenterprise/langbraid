package uk.appsthatmatter.langbraid.examples;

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
final class Models {

    private Models() {}

    static ChatModel fromArgs(String[] args) {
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

    static ClaudeModel claude(String model) {
        return ClaudeModel.builder(model).build();
    }

    static OpenAiModel openAi(String model) {
        return OpenAiModel.builder(model).build();
    }

    static GeminiModel gemini(String model) {
        return GeminiModel.builder(model).build();
    }

    static OllamaModel ollama(String model) {
        URI url = URI.create(System.getenv().getOrDefault("OLLAMA_URL", "http://localhost:11434"));
        return OllamaModel.builder(model).baseUrl(url).thinking(true).build();
    }

    static HuggingFaceModel huggingFace(String model) {
        return HuggingFaceModel.builder(model).build();
    }

    private static String model(String[] args, String fallback) {
        return args.length > 1 ? args[1] : fallback;
    }
}
