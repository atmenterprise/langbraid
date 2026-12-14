# M0 spikes

Throwaway code that tests the draft contracts in `langbraid-core` against two very different APIs. It is never published, and M2 replaces it.

Each model must use two tools, where the second needs an ID that only the first returns. A run fails if the answer is wrong, and otherwise saves a run record in `target/`.

From the repository root:

```sh
mvn -q install -DskipTests

# Ollama, with a model that supports tools
ollama pull qwen3:1.7b
mvn -q -f spikes/pom.xml exec:java -Dexec.args="ollama qwen3:1.7b"

# Claude, after `ant auth login` or with ANTHROPIC_API_KEY set. This makes a few billed calls.
mvn -q -f spikes/pom.xml exec:java -Dexec.args="claude"
```

`OLLAMA_URL` overrides the default of `http://localhost:11434`.
