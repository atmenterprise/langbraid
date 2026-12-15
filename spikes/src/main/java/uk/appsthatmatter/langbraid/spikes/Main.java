package uk.appsthatmatter.langbraid.spikes;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;

/** Runs the two-tool task against a real model. See the README. */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        String provider = args.length > 0 ? args[0] : "";
        ChatModel model = switch (provider) {
            case "claude" -> ClaudeSpike.fromEnv(args.length > 1 ? args[1] : "claude-opus-5-5");
            case "ollama" -> new OllamaSpike(
                    System.getenv().getOrDefault("OLLAMA_URL", "http://localhost:11434"),
                    args.length > 1 ? args[1] : "qwen3:1.7b", 8192);
            default -> throw new IllegalArgumentException("Use: claude|ollama [model]");
        };
        int[] deltas = new int[2];
        RunLog log = SpikeLoop.run(model, provider.equals("claude") ? 64000 : 4096, delta -> {
            switch (delta) {
                case ChatDelta.Text text -> {
                    deltas[0]++;
                    System.out.print(text.text());
                }
                case ChatDelta.Reasoning reasoning -> deltas[1]++;
                default -> { }
            }
        });
        Path file = Path.of("target", "run-record-" + provider + ".json");
        Files.createDirectories(file.getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(file.toFile(), log.export());
        System.out.printf("%n%ntext deltas: %d, reasoning deltas: %d, record: %s%n",
                deltas[0], deltas[1], file.toAbsolutePath());
        if (!log.answer().contains("58")) {
            throw new IllegalStateException("Wrong answer: " + log.answer());
        }
    }
}
