# Conversations

A conversation lets an agent remember what was said before. Each message is a turn, and each turn is a run of its own, with its own record, limits and cost. Before a new turn, LangBraid reads the earlier ones from the agent's run store and sends them to the model again.

```java
ConversationId id = ConversationId.random();
RunOptions options = RunOptions.defaults()
        .withUser("user-17")
        .withTenant("tenant-3")
        .withConversation(id);

agent.run("What is your refund policy?", options);
agent.run("And for sale items?", options);      // knows what "sale items" is about
```

Use the same ID to go on, also after a restart or in another process. An ID of your own works too: `new ConversationId("ticket-42")`.

The code in this guide is from [ConversationExample](../../examples/README.md#a-conversation), which runs without a model provider.

**Use a durable store.** Without `store(...)`, an agent keeps its runs in memory, until the process ends or there are too many. A turn for a forgotten conversation starts it again from nothing, without an error. `PostgresRunStore` keeps conversations until you [delete them](retention.md).

## Users and tenants

Every turn must have the same user and tenant as the first one, or also have none. Otherwise it fails with `ConversationAccessException`, and nothing is written. LangBraid compares the values that your application gives it. Checking who the user is remains the application's job.

Both values are stored as they are, and can't be redacted from run records. Use opaque IDs such as `user-17`, not names or e-mail addresses.

## What is sent again

- **Only completed turns.** A turn that failed, was cancelled or reached a limit is left out, with everything in it. Its run record remains.
- **Tool calls and their results**, as well as the input and the answer. An agent without tools gets only the inputs and the answers.
- **Reasoning, only while nothing changed.** If the instructions, tools, output type or model differ from an earlier turn's, the reasoning of that turn isn't sent, because providers can reject it. The same goes for a turn that a fallback model answered, or whose requests an interceptor changed.

Different agents can take turns in a conversation, if they use the same store. Graphs can't take part, and agents that are called as tools don't see the conversation.

Every turn sends all earlier ones, so each costs more than the last. A [compactor](context.md#compaction) replaces older turns with a summary when they no longer fit.

## One turn at a time

A new turn can't start before the last one has finished. Starting one then fails with one of these, and nothing is written:

| Exception | Means |
|---|---|
| `ConversationBusyException` | The last turn hasn't finished. `run()` is its run, and `isPaused()` says whether it waits for a decision. |
| `ConflictException` | Another turn started at the same moment. It is also the superclass of `ConversationBusyException`. |

`MissingTurnException` means that the run of an earlier turn is gone, or that the conversation is being deleted.

### When a turn is stuck

- **It waits for a decision.** Resume it with the decisions, as any paused run.
- **Its process ended.** `agent.resume(busy.run())` finishes it. The store can't tell a turn that still runs elsewhere from one whose process ended, so your application has to know. If you resume a run that is still running, one of the two fails with a `ConflictException`.
- **Nobody wants its answer any more.** Resume it with a cancellation that was already cancelled. It ends, and the next turn leaves it out:

```java
static void giveUp(Agent<String> agent, RunId run) {
    Cancellation cancelled = new Cancellation();
    cancelled.cancel();
    agent.resume(run, List.of(), RunOptions.defaults().withCancellation(cancelled));
}
```

## Reading and deleting

```java
Conversations conversations = new Conversations(agent.store());

Conversation conversation = conversations.read(id).orElseThrow();
for (ConversationTurn turn : conversation.turns()) {
    System.out.printf("%s  %s  %s%n", turn.at(), turn.agentName(), turn.run());
}

conversations.delete(id);
```

`turns()` lists every turn, also those that failed. `agent.runRecord(turn.run())` shows what happened in one.

**`read` and `delete` don't check who asks.** If a user chose the ID, check first that the conversation is theirs: `conversation.belongsTo(user, tenant)`. The [server](server.md#conversations) does this for its clients.

`delete` removes the turns and the runs they started. It fails with `ConversationBusyException` while the last turn is unfinished, and can be repeated if it was interrupted. It doesn't know about large results in a content store. Use [`Retention`](retention.md) to delete those too.
