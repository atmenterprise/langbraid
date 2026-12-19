# Streaming

`run` and `resume` take a callback that receives events while the run is in progress. The value they return is still the authoritative result: streamed text is provisional until its model call completes.

```java
RunResult<String> result = agent.run("Write a note about archiving", event -> {
    switch (event) {
        case RunEvent.TextDelta text -> screen.append(text.callId(), text.text());
        case RunEvent.AttemptDiscarded discarded -> screen.clear(discarded.callId());
        case RunEvent.ToolStarted tool -> screen.status("Running " + tool.toolName());
        default -> { }
    }
});
```

`RunEvent` is not sealed, so new events can be added without breaking you. Always keep a `default` branch.

## Events

| Event | Meaning |
|---|---|
| `RunStarted` | The run started, or resumed (`resumed()`) after a pause or crash |
| `ReasoningDelta` | Part of the model's account of its reasoning, for providers that return one |
| `TextDelta` | Part of the model's answer. Provisional until `MessageCompleted` |
| `AttemptDiscarded` | Throw away everything streamed for this call: the attempt failed and will be retried |
| `MessageCompleted` | The model's message is final, at `messageIndex()` in the conversation |
| `ToolStarted` | A tool is about to run. Not sent if the call is rejected or an interceptor answers it |
| `ToolFinished` | A tool finished: `SUCCEEDED`, `FAILED` or `REJECTED` |
| `DecisionRequested` | A tool call is waiting for a person. The run pauses once the other tools finish |
| `RunFinished` | The run ended: `COMPLETED`, `AWAITING_DECISION`, `LIMIT_REACHED`, `CANCELLED` or `FAILED` |
| `StepStarted` | A [graph](graphs.md) node is about to run |
| `StepFinished` | A graph node returned a new state, and `next()` says where the graph goes |

Every event has a header with the run ID, a sequence number, a time, the ID of the call it is about and the ID of the call that contains it. Use the call ID to keep the output of different model calls apart.

## Nested agents

An agent used as a tool streams its events into the same callback, under its own run ID. Its events' `parentCallId()` is the tool call that started it, so you can show its output inside that tool call, or skip it:

```java
RunId top = ...; // from the first RunStarted event
if (!event.runId().equals(top)) {
    return; // from a nested agent
}
```

## Ordering and speed

- Events from one run arrive one at a time, in order. They can arrive on different threads, because tools run in parallel on virtual threads.
- A slow callback slows the run. Events are never dropped.
- An exception thrown by the callback is logged and the run continues.

## Typed answers

For an agent with an output type, the JSON answer is streamed as `TextDelta` text. Only the returned object is checked against the schema. If the answer must be checked before anyone sees it, build the agent with `holdTextUntilChecked()`.

## Cancelling a run

Pass a `Cancellation`, and cancel it from any thread:

```java
Cancellation cancellation = new Cancellation();
RunOptions options = RunOptions.defaults()
        .withEvents(this::show)
        .withCancellation(cancellation);

executor.submit(() -> agent.run("Write a long report", options));
// Later, for example when the user presses Stop:
cancellation.cancel();
```

The run stops starting new calls, interrupts the model call in progress and the running tools, and returns `RunResult.Cancelled`. It does not wait for a tool that ignores the interrupt. The run record shows such a tool as `interrupted`, because its outcome is unknown, and anything it does afterwards is not recorded.

Tools that take a long time should check `context.cancellation().isCancelled()`, or register an action with `context.cancellation().onCancel(...)`.
