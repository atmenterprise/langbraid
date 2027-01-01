# Providers

Each provider is its own module, so an application only depends on the SDKs it uses. All of them implement `ChatModel`, pass the same [contract tests](plugins.md#test-it-with-the-contract), and can be swapped by changing one line.

| Provider | Module | Class | Credentials | Calls through |
|---|---|---|---|---|
| Claude | `langbraid-anthropic` | `ClaudeModel` | `ANTHROPIC_API_KEY` or `ant auth login` | Official Anthropic SDK |
| OpenAI | `langbraid-openai` | `OpenAiModel` | `OPENAI_API_KEY` | Official OpenAI SDK, Responses API |
| Gemini | `langbraid-gemini` | `GeminiModel` | `GEMINI_API_KEY`, or Vertex AI settings | Official Google Gen AI SDK |
| Ollama | `langbraid-ollama` | `OllamaModel` | None | Ollama's HTTP API |
| Hugging Face | `langbraid-huggingface` | `HuggingFaceModel` | `HF_TOKEN` | The router's OpenAI-compatible API |

## What is the same everywhere

- **One attempt per call.** SDK retries are turned off. LangBraid retries temporary failures itself (see `RetryPolicy`) and records every attempt.
- **Errors say whether to retry.** `ModelException.retryable()` is true for rate limits, server errors, timeouts and streams that end early, and false for bad requests and rejected credentials.
- **Streams can be interrupted.** Cancelling a run stops a call within moments, even while the provider is still sending.
- **Provider content is kept.** Reasoning signatures and similar data are stored with the message and sent back unchanged to the provider that produced them. Another provider never receives them.
- **Capabilities are reported, never faked.** `model.info()` says whether a model supports tools and structured output. An agent with tools fails when it is built if the model has none. Without structured output, typed answers are asked for through a tool call instead.

Most APIs don't tell LangBraid how large a model's context window is. Set `contextWindow` on the model, so that an agent can [keep its calls within it](context.md#the-budget). With Ollama, `contextSize` does this.

Every request is built only from what the agent was given. Nothing is added to the instructions or messages without your knowing: the texts LangBraid itself adds, such as a repair request, come from `Prompts`, which you can replace.

### Waits after a rate limit

If a provider says how long to wait, LangBraid waits at least that long before the next attempt. If the run hasn't got that much time left, the call fails at once. All five providers' answers are read. To stay below a rate limit in the first place, use a [`ModelLimiter`](limits.md#model-limiters).

### Counting tokens

Close to an agent's context budget, LangBraid asks the provider to count a request's tokens:

| Provider | Counts |
|---|---|
| Claude | Yes, with a rate limit of its own |
| OpenAI | Yes |
| Gemini | On Vertex AI. With the Developer API, only requests without instructions, tools and an output schema. |
| Ollama, Hugging Face | No. LangBraid estimates. |

If counting fails, the estimate is used. `model.countTokens(request)` asks for a count yourself.

### Adding tools during a run

An agent can get more tools while it runs, for example by [loading a skill](skills.md#a-skills-tools). Normally LangBraid then starts a new segment, without the earlier reasoning and the prompt cache. Claude and OpenAI have APIs that add tools to the same conversation instead:

```java
ClaudeModel.builder("claude-opus-5-5").toolAdditions(true).build()
```

**This is off by default, and hasn't been confirmed against the live APIs.** Try it with your model before you rely on it.

- **Claude:** a beta feature. Anthropic documents it for Fable 5, 5.1 and 5.2, Mythos 5, 5.1 and 5.2, Opus 4.8, 5, 5.5 and 5.6, Sonnet 5.5 and 5.6, and Haiku 5.5, but not on Bedrock or Google's own Claude service. Other models reject the request. With Sonnet 5.5, requests with added tools have no refusal fallback.
- **OpenAI:** the documentation doesn't say which models accept it. Its guide to tool search, which uses the same kind of item, asks for `gpt-5.4` or later.

## Fallback models

`FallbackModel` tries models in order. It moves to the next one only when a model fails with a temporary error before sending any output, so an answer never mixes output from two models:

```java
ChatModel model = FallbackModel.of(
        ClaudeModel.builder("claude-opus-5-5").build(),
        OpenAiModel.builder("gpt-5.2").build());
```

A failure after output has started ends the attempt instead, and the agent's `RetryPolicy` starts again with the first model. A permanent error, such as a bad request, is never passed to the next model. The fallback offers only the capabilities that every model has.

If a provider asks for a wait, its model is passed over until then while another model is ready sooner. When every model fails, the next attempt waits only for the one that is ready first.

The run record shows each move: the model left, the model tried next, and the error that was the reason. Each attempt sent to a fallback names its model, and the call's `provider` and `model` are those of the model that answered.

## Costs and cost limits

LangBraid doesn't know what models cost, so the application supplies prices:

```java
Prices prices = Prices.builder("USD")
        .price("anthropic", "claude-opus-5-5", Price.perMillionTokens("5", "25"))
        .price("openai", "gpt-5.2", Price.perMillionTokens("1.75", "14"))
        .build();

Agent<String> agent = Agent.builder("researcher")
        .model(model)
        .prices(prices)
        .limits(Limits.defaults().withMaxCost("2.50"))
        .build();
```

Prices are matched by the provider and model names that `model.info()` gives. With prices, the run record shows each model call's cost and the price it was calculated with, and the run's total, which includes the agents and graphs it called. An agent called as a tool uses its caller's prices unless it has its own.

A cost limit needs a price for every model the agent may call, fallbacks included: `build()` fails otherwise. Before each call, the run reserves what the call could cost: its input, estimated at four characters a token, and `maxOutputTokens` of output. The call isn't made if that could take the run, or any run that called it, past its limit, and the run ends with `Limit.COST`. The input estimate can be low, so a run can go slightly past its limit.

### Cached tokens

Providers charge less for input they have cached, and some charge more for writing it. `Usage` and the run record give these tokens separately, as part of the input tokens. Give their prices too:

```java
Price.perMillionTokens("5", "25").withCacheReads("0.50").withCacheWrites("6.25")
```

The numbers are examples: take the real ones from the provider. Without them, cached tokens cost as much as any other input, so the reported cost can be too high or too low.

| Provider | Reports |
|---|---|
| Claude | Reads and writes |
| OpenAI | Reads, and writes if the API gives them |
| Gemini | Reads |
| Hugging Face | Reads, if the inference provider gives them |
| Ollama | Nothing |

A cost limit doesn't count on the cache: it reserves the highest input price.

### Where costs can be wrong

- **Claude's refusal fallback.** If Anthropic's fallback model answers, the tokens of every attempt are added up and priced as the model you configured, although another one wrote the answer. Turn `refusalFallback` off if that matters.
- **One-hour cache writes.** There is one price for cache writes. LangBraid asks for Claude's default, five-minute cache. If your own client makes it write a one-hour cache, which costs more, the cost is too low.

Treat these costs as an estimate, and the provider's bill as the truth.

## Claude

```java
ChatModel model = ClaudeModel.builder("claude-opus-5-5")
        .effort(ClaudeModel.Effort.HIGH)
        .build();
```

| Setting | Default | Notes |
|---|---|---|
| `effort` | `HIGH` | How much the model thinks |
| `reasoning` | `SUMMARIZED` | Stream and record a summary of the model's reasoning, or `OMITTED` |
| `promptCaching` | On | Each call reuses the cache from the previous one |
| `refusalFallback` | On, where supported | A refused request may be answered by Anthropic's fallback model; the response names the model that answered |
| `contextWindow` | Not set | The model's context window in tokens |
| `toolAdditions` | Off | See [Adding tools during a run](#adding-tools-during-a-run) |
| `client` | From the environment | Pass an `AnthropicClient` for another base URL or credentials |

## OpenAI

```java
ChatModel model = OpenAiModel.builder("gpt-5.2")
        .effort(OpenAiModel.Effort.HIGH)
        .build();
```

| Setting | Default | Notes |
|---|---|---|
| `reasoning` | On | Turn off for models that don't reason, which reject reasoning settings |
| `effort` | The model's own | `NONE` to `XHIGH` |
| `temperature` | The model's own | Most reasoning models accept only their default |
| `contextWindow` | Not set | The model's context window in tokens |
| `toolAdditions` | Off | See [Adding tools during a run](#adding-tools-during-a-run) |
| `client` | From `OPENAI_*` variables | Pass an `OpenAIClient` for another base URL, organisation or project |

Nothing is stored at OpenAI (`store: false`). Every call sends the whole conversation, and the model's reasoning is carried to the next call as encrypted content that only OpenAI can read. Tool and output schemas are sent with `strict: false`, because strict schemas must require every field; LangBraid checks arguments and answers against the schema itself.

## Gemini

```java
ChatModel model = GeminiModel.builder("gemini-3-flash-preview")
        .thinkingLevel(GeminiModel.ThinkingLevel.HIGH)
        .build();
```

| Setting | Default | Notes |
|---|---|---|
| `thoughts` | On | Stream and record summaries of the model's thinking |
| `thinkingLevel` | The model's own | `MINIMAL` to `HIGH` |
| `temperature` | The model's own | Google recommends the default for Gemini 3 |
| `contextWindow` | Not set | The model's context window in tokens |
| `client` | From the environment | Pass a `Client` for Vertex AI or another base URL |

Gemini attaches thought signatures to the parts it returns, and requires them back on later calls when the model used tools. LangBraid keeps each part exactly as Gemini sent it. Each request turns the SDK's retries off, so this also holds for a client you supply. Gemini doesn't always give tool calls an ID, so LangBraid makes one that is the same on every replay.

## Ollama

```java
ChatModel model = OllamaModel.builder("qwen3:1.7b").thinking(true).build();
```

| Setting | Default | Notes |
|---|---|---|
| `baseUrl` | `http://localhost:11434` | |
| `contextSize` | 8,192 tokens | Ollama's own default is small enough to cut off a conversation silently. The agent's [budget](context.md#the-budget) follows from it, about 5,300 tokens by default. A larger one needs more memory. |
| `thinking` | The model's own | |
| `temperature`, `seed` | The model's own | Set both for repeatable answers |

Structured output uses Ollama's `format` field. Small local models often call tools badly. Tool errors that say what to do next help them recover.

## Hugging Face

```java
ChatModel model = HuggingFaceModel.builder("openai/gpt-oss-120b")
        .provider("fastest")
        .build();
```

| Setting | Default | Notes |
|---|---|---|
| `provider` | Chosen by Hugging Face | An inference provider such as `cerebras` or `together`, or a policy: `fastest`, `cheapest` or `preferred` |
| `tools`, `structuredOutput` | On | Turn off what the model or provider can't do |
| `contextWindow` | Not set | The model's context window in tokens |
| `token` | `HF_TOKEN` | |
| `baseUrl` | `https://router.huggingface.co/v1` | |
| `temperature`, `seed` | The provider's own | |

Support for tools and structured output varies by model and by provider. Check the model's page on Hugging Face and turn off what it lacks, so that problems show up when the agent is built rather than during a run. Reasoning that a provider streams (as `reasoning_content` or `reasoning`) is recorded, but not sent back, because providers differ in whether they accept it.

## Recording provider tests

The contract tests for each provider replay recorded HTTP traffic, so they run offline. For OpenAI, Gemini, Hugging Face and Claude the recordings are hand-written from each API's documentation until they are recorded live. To record them against the real service, set the provider's credentials and run:

```sh
mvn -pl langbraid-openai test -Dlangbraid.cassettes=record
```

Headers are never saved, so recordings contain no credentials. Recording makes a few billed calls.
