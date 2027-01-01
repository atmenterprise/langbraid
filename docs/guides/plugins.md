# Plugins

Everything an agent uses is passed to its builder: there is no classpath scanning and no global registry. Each extension point is a small interface in `langbraid-core`, and no public signature contains a provider SDK or JSON library type. JSON is passed as strings.

| To add | Implement | Pass it with |
|---|---|---|
| A tool | `Tool`, or `Tools.of(...)` | `tools(...)` |
| Tools chosen when a run starts | `ToolProvider` | `toolProvider(...)` |
| A check or change around model calls | `ModelInterceptor` | `interceptModel(...)` |
| A check or change around tool calls | `ToolInterceptor` | `interceptTools(...)` |
| The texts LangBraid sends to the model | `Prompts` | `prompts(...)` |
| A model provider | `ChatModel` | `model(...)` |
| Somewhere to keep run journals | `RunStore` | `store(...)` |
| Somewhere to keep large tool results | `ContentStore` | `contentStore(...)` |
| A way to shorten long conversations | `Compactor` | `compactor(...)` |
| Instructions that are loaded when needed | `Skill` | `skills(...)` |
| Telemetry | `RunObserver` | `observer(...)` |

## Tools

`Tools.of` covers most tools: the input record becomes the JSON Schema, and the return value becomes the result (a `String` as it is, a `ToolOutput` as it is, anything else as JSON).

```java
Tool search = Tools.of("search_docs", "Search the documents.", Query.class,
        ToolEffect.READ_ONLY, (query, context) -> ToolOutput.of(find(query.text()))
                .withSources(List.of(new ToolOutput.Source("Archiving", "https://example.com/archiving"))));
```

To write a tool by hand, implement `Tool`: `spec()` returns its name, description, input schema and effect, and `call(argumentsJson, context)` runs it. LangBraid checks the arguments against the schema before `call`, and again after a person replaces them.

**Effects.** `READ_ONLY` and `IDEMPOTENT` tools may run again after a crash; an `IDEMPOTENT` tool gets the same `context.idempotencyKey()` each time, so pass it to the system that makes the change. A `SIDE_EFFECT` tool is never repeated without asking a person.

**Errors.** An exception becomes an error result that the model sees, without a stack trace, so the model can try again. Say what to do next in the message: small models in particular recover much better. Throw `FatalToolException` to stop the run instead. If a tool that makes a change can't tell whether the change happened, for example because the connection was lost, throw `OutcomeUnknownException`: a `SIDE_EFFECT` tool then pauses the run with `OUTCOME_UNKNOWN`, and a person decides whether it runs again.

**Another agent as a tool.** `agent.asTool("description")` turns an agent into a tool. It shares the caller's limits and its events stream into the caller's callback. If it pauses for approval, the caller's run pauses too: `pending()` lists the agent's calls, with `askedBy` naming the agent, and resuming the caller with decisions for them resumes the agent's run. This works however deep the agents are nested.

**Tools from MCP servers.** `langbraid-mcp` offers the tools of MCP servers, written in any language. See [MCP](mcp.md).

### Tool providers

A `ToolProvider` is asked for its tools once, when a run starts. They stay fixed for that run, because some providers reject a conversation whose tools changed. Two tools with the same name fail the run.

## Interceptors

Interceptors run in the order given, the first outermost. They can observe a call, change it, answer it without calling `next`, or block it by throwing.

```java
ModelInterceptor noSecrets = (request, context, next) -> {
    ChatResponse response = next.proceed(request);
    if (containsSecret(response.message().text())) {
        throw new ModelException("The answer contained a secret", false, null);
    }
    return response;
};

ToolInterceptor audit = (call, context, next) -> {
    log.info("{} called {}", context.agentName(), call.name());
    return next.proceed(call);
};

Agent.builder("writer").model(model).interceptModel(noSecrets).interceptTools(audit) ...
```

A model interceptor sees each attempt, so retries pass through it again. Don't change earlier messages, instructions or tools: providers can reject their own reasoning when anything before it changed. Add new messages instead.

If you build a new `ChatRequest`, pass on everything the old one had, also `toolAdditions()`. The shorter constructors leave them out, and then the model doesn't get the tools of a [skill](skills.md#a-skills-tools) that it loaded.

## Prompts

When LangBraid itself needs to tell the model something, such as that an answer didn't match the schema or that a person rejected a tool call, the text comes from `Prompts`. Override any of its methods to change the wording or language:

```java
Prompts prompts = new Prompts() {
    @Override
    public String toolRejected(String toolName, String reason) {
        return "Not allowed: " + reason;
    }
};
```

## Model providers

A provider implements two methods:

```java
public interface ChatModel {
    ModelInfo info();
    ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) throws ModelException;
}
```

Rules a provider must follow, which the contract tests check:

- **Block, and make one attempt.** Turn off the SDK's own retries. Throw `ModelException` with `retryable` true only when the same request may succeed later.
- **Stream on the calling thread.** Pass each piece of text or reasoning to `onDelta` as it arrives, and make the final message's text equal the streamed text.
- **Stop when interrupted.** Throw promptly and keep the thread's interrupt flag set. If the HTTP client ignores interrupts, read the stream on another thread, as `langbraid-openai` and `langbraid-gemini` do.
- **Report stop reasons truthfully.** Return `TOOL_CALLS` only when tool calls are complete, and `MAX_TOKENS` when output was cut off, even if the provider says otherwise.
- **Give every tool call an ID**, and make one that is the same on every replay if the provider gives none.
- **Keep your own content.** Put anything the provider needs back, such as signatures, in `ProviderData` with your provider name, send it back unchanged, and ignore `ProviderData` from other providers.
- **Report capabilities honestly** in `ModelInfo`. Never send a request the model can't handle. Report `TOOL_ADDITIONS` only if the model accepts tools that are added during a conversation.

Three more things are optional. Without them, LangBraid estimates or uses its defaults:

- The model's context window in `ModelInfo`, which gives its agents a [context budget](context.md).
- `countTokens(request)`, if the provider can count a request's tokens. Return an empty result if it can't.
- The wait that the provider asked for, as `retryAfter` of the `ModelException`.

### Test it with the contract

`langbraid-test` includes `ChatModelContract`, the same tests every built-in provider passes. Extend it and point your model at the given address:

```java
class MyModelContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        return MyModel.builder("my-model").baseUrl(baseUrl).build();
    }

    @Override
    protected URI upstream() {
        return URI.create("https://api.example.com");
    }
}
```

The tests replay cassettes from `src/test/resources/cassettes`, one per test, and check that every request matches the recorded one exactly. Record them once against the real service with `-Dlangbraid.cassettes=record`. Request headers are never saved. If you can't call the service, write the responses by hand with a `null` request, and run once with `-Dlangbraid.cassettes=fill` to save the requests your model sends.

## Run stores

```java
public interface RunStore {
    void append(RunId run, long expectedSequence, List<JournalEntry> entries) throws ConflictException;
    List<JournalEntry> read(RunId run);

    // These have defaults. Override them where the store can do better.
    default boolean exists(RunId run) { ... }
    default List<JournalEntry> readFromLast(RunId run, String type) { ... }
    default void delete(RunId run) { ... }
    default boolean deleteIfLast(RunId run, JournalEntry last) { ... }
    default List<JournalEnd> listByLastEntry(String type, Instant before, JournalEnd after, int limit) { ... }
}
```

`append` writes all the entries or none, and only if the run has exactly `expectedSequence` entries; otherwise it throws `ConflictException`. That one rule is what stops two workers resuming the same run from both continuing. Store each entry exactly as given.

`exists` and `readFromLast` read the whole journal unless you override them. `readFromLast` returns the entries from the last one of a type to the end, or an empty list if there is none. `delete` throws `UnsupportedOperationException` unless you override it. Never delete a run while it is running, or a nested run before the run that started it has finished: resuming that run would start the nested one again. Don't delete runs that `langbraid-server` started this way either: its own entries remain, so a client that resumes the run, or repeats its idempotency key, would start it again. `Retention`, and the server's `retention()` for runs that it started, check all this and delete saved content too.

`listByLastEntry` finds old runs for `Retention.deleteFinishedBefore`, one page at a time, and throws `UnsupportedOperationException` unless you override it. Without it, an application can still delete runs by their IDs. `deleteIfLast` deletes a journal only if it still ends the same way. Override it if several processes use the store, so that checking and deleting are one step.

`RunStoreContract` in `langbraid-test` checks a store, including crash tests that stop a run before and after every journal write and then resume it:

```java
class MyStoreTest extends RunStoreContract {
    @Override
    protected RunStore store() {
        return new MyStore(dataSource);
    }
}
```

`InMemoryRunStore` and `PostgresRunStore` both pass it.

## Content stores

A `ContentStore` keeps [large tool results](context.md#large-tool-results) outside the journal. Implement three methods:

```java
void saveBytes(RunId run, ContentRef ref, byte[] utf8);
Optional<StoredBytes> readBytes(RunId run, ContentRef ref, long offset, int length);
void delete(RunId run);
```

Don't override the others: they encode, hash and check the text in the same way for every store. Content belongs to one run. The same text from two runs is kept twice, so that either can be deleted. When `saveBytes` returns, the text must be stored as safely as the store can, because the journal refers to it from then on.

`ContentStoreContract` in `langbraid-test` checks a store. It needs space for about 20 MB:

```java
class MyContentStoreTest extends ContentStoreContract {
    @Override
    protected ContentStore store() {
        return new MyContentStore(bucket);
    }
}
```

`InMemoryContentStore`, `FileContentStore` and `PostgresContentStore` all pass it. Whether content survives a restart depends on the store, so test that separately.

## Observe runs

A `RunObserver` is told when each run segment starts, and returns a `RunObservation` that hears about its model calls, tool calls and end. Every method has a default, so implement only what you need:

```java
RunObserver slowCalls = segment -> new RunObservation() {
    @Override
    public ModelCallObservation modelCallStarted(String callId, ModelInfo model, ChatRequest request) {
        long started = System.nanoTime();
        return new ModelCallObservation() {
            @Override
            public void ended(ChatResponse response, Throwable failure) {
                report(model.model(), System.nanoTime() - started);
            }
        };
    }
};
```

Observers are called on the run's threads, so return quickly. An exception from an observer is logged and never affects the run.
