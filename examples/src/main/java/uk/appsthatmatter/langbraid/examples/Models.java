package uk.appsthatmatter.langbraid.examples;

import java.net.URI;
import uk.appsthatmatter.langbraid.anthropic.ClaudeModel;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.ollama.OllamaModel;

/** Chooses the model from the command line: {@code claude [model]} or {@code ollama [model]}. */
final class Models {

    private Models() {}

    static ChatModel fromArgs(String[] args) {
        String provider = args.length > 0 ? args[0] : "";
        return switch (provider) {
            case "claude" -> claude(model(args, "claude-opus-5-5"));
            case "ollama" -> ollama(model(args, "qwen3:1.7b"));
            default -> throw new IllegalArgumentException(
                    "Give the provider: claude or ollama, optionally followed by a model");
        };
    }

    static ClaudeModel claude(String model) {
        return ClaudeModel.builder(model).build();
    }

    static OllamaModel ollama(String model) {
        URI url = URI.create(System.getenv().getOrDefault("OLLAMA_URL", "http://localhost:11434"));
        return OllamaModel.builder(model).baseUrl(url).thinking(true).build();
    }

    private static String model(String[] args, String fallback) {
        return args.length > 1 ? args[1] : fallback;
    }
}
