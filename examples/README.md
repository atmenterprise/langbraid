# Examples

Runnable examples, which replace the M0 spikes. They are built with the project but never published.

From the repository root, build once:

```sh
mvn -q install -DskipTests
```

## The same agent on two providers

`StreamingExample` streams an agent that needs two tools, then prints the run's timeline. Only the model changes:

```sh
# Ollama, with a model that supports tools. OLLAMA_URL overrides http://localhost:11434.
ollama pull qwen3:1.7b
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.StreamingExample -Dexec.args="ollama qwen3:1.7b"

# Claude, after `ant auth login` or with ANTHROPIC_API_KEY set. This makes a few billed calls.
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.StreamingExample -Dexec.args="claude"
```

## One feature of each provider

| Example | Shows |
|---|---|
| `ClaudeReasoningExample` | Claude streams a summary of its reasoning, at the effort you choose |
| `OllamaStructuredOutputExample` | Ollama's `format` field makes a local model's answer follow the output record's schema |

```sh
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.ClaudeReasoningExample
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.OllamaStructuredOutputExample
```
