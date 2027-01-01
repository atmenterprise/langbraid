# Deleting old data

LangBraid keeps runs until you delete them. Nothing is deleted on a schedule, so call `Retention` from a job of your own.

```java
Retention retention = new Retention(store).withContent(contents);
Instant before = Instant.now().minus(Duration.ofDays(90));

System.out.println(retention.dryRun().deleteFinishedBefore(before));   // deletes nothing
RetentionReport report = retention.deleteFinishedBefore(before);
```

**Start with a dry run.** Its report says how many runs and conversations would go, and why others are kept. Deleted data can't be restored.

**Name every content store.** [Large tool results](context.md#large-tool-results) are kept outside the run store. Pass all the stores that your agents use, or have ever used, to `withContent`. `agent.contentStores()` and `graph.contentStores()` list those of an agent or graph and everything it calls. If you name no store, runs with saved content are kept. **If you name some and forget one, its content stays behind and nothing tells you.**

| Method | Deletes |
|---|---|
| `deleteFinishedBefore(instant)` | Runs and conversations whose last entry is older, with the runs they started |
| `deleteRun(run)` | One run and the runs it started |
| `deleteConversation(id)` | All turns of a conversation |

`withBeforeRun(...)` is called before each run is deleted, for example to export its record. If it throws, the deletion stops there. It can get a run again after an interrupted deletion, and runs that have no record, because they never started or are already gone. `runRecord` fails for those, so skip them. Don't catch its exceptions instead: that would also delete a run whose export failed.

```java
.withBeforeRun(run -> {
    List<JournalEntry> journal = store.read(run);
    if (!journal.isEmpty() && !journal.getFirst().endsRun()) {
        archive.save(run, agent.runRecord(run).toJson());
    }
})
```

## What is kept

- **Unfinished runs**, such as those that wait for a decision, however old they are. Resume them, or [give them up](conversations.md#when-a-turn-is-stuck), and they can be deleted later.
- **Single turns.** A conversation is deleted as a whole, after its last turn is old enough.
- **Runs started by another run.** They go together with it.

The report's `kept()` counts what was kept, by reason. Runs that haven't finished are counted only when you ask for one with `deleteRun`, because `deleteFinishedBefore` doesn't look at them.

## Runs that a server started

Use the server's own `retention()`, on `LangbraidServer` or `McpServer`. Only it also deletes what the server keeps about a run, such as its events:

```java
server.retention().deleteFinishedBefore(before);
```

Idempotency keys of deleted runs are remembered for 30 days, or what `withDeletedKeysKeptFor` sets. Until then, a repeated request gets HTTP 410 (`run_deleted`). The next `deleteFinishedBefore` after that forgets the key, and the same key then starts a new run. So keep keys for longer than any client goes on retrying.

Clients can delete their own [conversations](server.md#conversations).

## PostgreSQL

Finding old runs needs an index. A table that LangBraid 0.1.2 creates has it. **If your table is from 0.1.0 or 0.1.1, add it once:** run the statement that `createIndexSql()` of your `PostgresRunStore` returns. It blocks writes to the table while it runs. For a large table, use `create index concurrently` with the same columns instead, outside a transaction. Without the index, each page of results reads the whole table.

A store of your own must support `delete` and `listByLastEntry` (see [Plugins](plugins.md#run-stores)). Without the second, you can still delete runs by their IDs.

## Personal data

The user and tenant of a run are stored as they are, and appear in exported run records, where they **can't be redacted**. Use opaque IDs that mean nothing outside your application, so that the IDs identify nobody once you delete your own record of a user.

Prompts, answers and tool results are in the journal too, and can identify people themselves. They can be redacted in exports, but the store has them until the run is deleted.
