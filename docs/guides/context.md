# Context

A model can read only so much at once: its context window. LangBraid can work out how much fits, save large tool results elsewhere, and replace older messages with a summary. The run record shows what was sent in each call.

| Feature | Default |
|---|---|
| Budget | On if the model reports its context window. Ollama always does, other providers only if you set it. |
| Saving large tool results | Off until you set a `contentStore` |
| Compaction | Off until you set a `compactor`. Each summary is one or more model calls. |

All three together, from [ContextExample](../../examples/README.md#a-log-that-is-larger-than-the-context), which runs without a model provider:

```java
Agent.builder("operator")
        .model(model)
        .instructions("Find the cause in the log. Read on with read_result until you have"
                + " it. Answer in one sentence.")
        .tools(Tools.of("read_log", "Reads a service's log.", LogRequest.class,
                ToolEffect.READ_ONLY, (request, context) -> log()))
        .contentStore(contents)
        .compactor(Compactor.summarising())
        // Each summary is a model call too.
        .limits(Limits.defaults().withMaxModelCalls(40))
        .build();
```

## The budget

The budget is how many tokens a call's input may have: the window, less space for the answer, less a tenth of the window, because counts are estimates. The space for the answer is the agent's `maxOutputTokens` (16,000 by default), or a quarter of the window if that is more than half of it.

| Window | `maxOutputTokens` | Budget |
|---|---|---|
| 8,192, Ollama's default here | 16,000 | 5,325 |
| 32,768 | 16,000 | 13,492 |
| 32,768 | 4,000 | 25,492 |
| 200,000 | 16,000 | 164,000 |

**Ollama's default is small.** Instructions, tools and messages share about 5,300 tokens. Raise it if the model and your memory allow it, and set `maxOutputTokens` so that the answer doesn't take half of it:

```java
Agent.builder("operator")
        .model(OllamaModel.builder("qwen3:1.7b").contextSize(32_768).build())
        .maxOutputTokens(4_000)
```

**Other providers have no budget until you set the window**, which their APIs don't tell LangBraid. Look it up in the provider's documentation:

```java
ClaudeModel.builder("claude-opus-5-5").contextWindow(200_000).build()
```

To set the budget yourself, for example to spend less, use a policy:

```java
.contextPolicy(ContextPolicy.defaults().withMaxInputTokens(50_000))
```

`ContextPolicy.unlimited()` turns the budget off.

### When a call doesn't fit

First, older messages are summarised, if there is a compactor. Then the newest tool results are shortened. If the call still doesn't fit, the run ends with `Limit.CONTEXT`, as a `RunResult.LimitReached`. Messages that were already sent are never changed.

### How tokens are counted

Tokens are estimated at four characters each, and corrected by what the provider reported for the call before. From 80% of the budget, the provider is asked to count, if it can (see [Providers](providers.md#counting-tokens)). It isn't asked if the agent has model interceptors, because they can change the request. Estimates can be wrong, particularly for text that isn't English, so a provider can still refuse a call that seemed to fit.

### What was sent

The record and the timeline show each call's size by section:

```text
context    1624 of 5325 tokens, estimated: instructions 24, tools 136, summary 93, input 9, messages 17, tool_results 1345
```

The sections are `instructions`, `skills`, `tools`, `output_schema`, `input`, `summary`, `earlier_turns`, `messages` and `tool_results`. A call that writes a summary has `summarised`.

## Large tool results

Without a content store, each tool result is sent whole, unless it doesn't fit the budget. With one, a result over 16 KiB is saved, or a smaller one if the budget is small. The model gets its first 2 KiB, its ID, and a tool, `read_result`, to read the rest in parts.

```java
.contentStore(new FileContentStore(Path.of("/var/lib/my-app/content")))
.contextPolicy(ContextPolicy.defaults().withResultSize(32 * 1024, 4 * 1024))
```

| Store | Keeps content |
|---|---|
| `InMemoryContentStore` | In memory, up to 128 MiB by default. Then it forgets what was used least recently, **even if an unfinished run needs it**. For tests and short runs. |
| `FileContentStore` | In files in one directory. Every process that resumes the runs must see that directory. |
| `PostgresContentStore` | In the table `langbraid_content`. Call `createTableIfMissing()` once. |

- **Resuming needs the content.** If it is gone, resuming fails with `MissingContentException`, and if it changed, with `ChangedContentException`.
- **If saving fails,** the run goes on. The model gets the start of the result, and the rest is lost.
- **Only its own runs.** `read_result` reads what this run saved, and earlier turns of the same conversation.
- **Agents called as tools** need a content store of their own.
- **It changes the agent.** Adding a content store adds a tool, so paused runs of the earlier agent resume only with `allowingChangedAgent()`. A policy or a compactor doesn't have this effect.
- **It must be deleted too.** Saved content isn't in the run store. See [Deleting old data](retention.md).

## Compaction

`Compactor.summarising()` asks the agent's own model to summarise the older messages once a call takes more than about 85% of the budget. The instructions, the tools, the latest input and the latest steps stay as they are. In a [conversation](conversations.md), later turns go on from the summary.

`build()` fails if an agent has a compactor but no budget.

- **It costs model calls.** They count towards the run's limits, tokens and cost, so you may need a higher `maxModelCalls`.
- **It loses detail.** Reasoning is dropped, and the prompt cache starts again. The journal and the run record keep every message, so you can always see what was summarised.
- **Its text isn't streamed.**

**A summary can carry misleading text on.** Tool results can contain text that tries to instruct the model. A summary of them is written by a model, and may repeat such text as if it were part of the task. So keep `requireApproval` on every tool whose effect matters. Approval is checked by LangBraid, and doesn't depend on what the model read.

To summarise in another way, or with a cheaper model, implement `Compactor`. Model calls that your own compactor makes aren't counted in the run's limits or cost.
