# Quickstart

You will build an agent that calls a tool and streams its answer, then print a record of what it did. You need Java 21 or later, Maven 3.9 or later, and one model:

| Model | What you need |
|---|---|
| Ollama (free, local) | [Ollama](https://ollama.com) running, and `ollama pull qwen3:1.7b` |
| Claude | `ANTHROPIC_API_KEY`, or `ant auth login` |
| OpenAI | `OPENAI_API_KEY` |
| Gemini | `GEMINI_API_KEY` |
| Hugging Face | `HF_TOKEN`, a token with permission to call Inference Providers |

## 1. Add LangBraid

Import the BOM, then add the core and one provider module without versions:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>uk.appsthatmatter.langbraid</groupId>
            <artifactId>langbraid-bom</artifactId>
            <version>0.1.1</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>uk.appsthatmatter.langbraid</groupId>
        <artifactId>langbraid-core</artifactId>
    </dependency>
    <dependency>
        <groupId>uk.appsthatmatter.langbraid</groupId>
        <artifactId>langbraid-ollama</artifactId>  <!-- or -anthropic, -openai, -gemini, -huggingface -->
    </dependency>
</dependencies>
```

To try the version in development, run `mvn install -DskipTests` in a clone of this repository and use `0.1.2-SNAPSHOT`.

## 2. Write the agent

A tool is a name, a description, a record for its input and a function. The record becomes the JSON Schema the model sees, and LangBraid checks the model's arguments against it before the function runs.

```java
record City(String name) {}

ChatModel model = OllamaModel.builder("qwen3:1.7b").build();

Tool weather = Tools.of("get_weather", "Today's weather in a city.", City.class,
        ToolEffect.READ_ONLY, (city, context) -> "Sunny and 21°C in " + city.name());

Agent<String> agent = Agent.builder("forecaster")
        .model(model)
        .instructions("Use the tools. Answer in one sentence.")
        .tools(weather)
        .build();
```

`ToolEffect` says whether a tool is safe to repeat. It matters when a run resumes after a crash, so describe it truthfully: `READ_ONLY`, `IDEMPOTENT` or `SIDE_EFFECT`.

## 3. Run it and stream the answer

```java
RunResult<String> result = agent.run("What is the weather in Leeds?", event -> {
    switch (event) {
        case RunEvent.TextDelta text -> System.out.print(text.text());
        case RunEvent.ToolStarted tool -> System.out.println("[" + tool.toolName() + "]");
        case RunEvent.MessageCompleted done -> System.out.println();
        default -> { }
    }
});
```

Keep the `default` branch: new event types may be added. If you only want the answer, `agent.call("...")` returns it directly.

## 4. See what happened

```java
System.out.println(RunTimeline.render(agent.runRecord(result.run())));
```

The timeline lists each model call with what was sent, the tool call and its result, the tokens used and how long each step took. The same record can be exported as JSON with `record.toJson()`.

## Try it without writing anything

The code above is `QuickstartExample` in [examples/](../../examples). From the repository root:

```sh
mvn -q install -DskipTests
mvn -q -pl examples exec:java -Dexec.mainClass=uk.appsthatmatter.langbraid.examples.quickstart.QuickstartExample -Dexec.args="ollama"
```

Replace `ollama` with `claude`, `openai`, `gemini` or `huggingface`, optionally followed by a model name.

## Next

- [Providers](providers.md): settings and features of each model provider
- [Streaming](streaming.md): every event, and cancelling a run
- [Conversations](conversations.md): remember what was said before
- The [README](../../README.md#approval-pause-and-resume): typed answers, approvals and resuming after a crash
