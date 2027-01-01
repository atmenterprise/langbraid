# LangBraid for Python

A client for the [LangBraid server](../../docs/guides/server.md). It starts agent and graph runs, streams them, makes decisions and reads run records. The agents run in the Java application; this client never runs them itself.

It needs Python 3.10 or later, and nothing else.

```python
from langbraid import Client

client = Client("https://agents.example.com", token=token)

run = client.start("orders", {"item": "tea", "draft": "", "notes": []},
                   idempotency_key="order-42")

stream = client.events(run["id"])
for event in stream:
    if event.type == "text_delta":
        print(event.data["text"], end="")
print(stream.texts.by_operation)  # the whole text of each message

if stream.run["status"] == "awaiting_decision":
    call = stream.run["pending"][0]
    client.approve(run["id"], call["callId"], reason="Looks right")
    client.wait(run["id"])

record = client.record(run["id"])
```

An agent can hold a conversation over many runs. Choose an ID and pass it with each message:

```python
chat = str(uuid.uuid4())
first = client.start("support", "What is your refund policy?", conversation=chat)
client.wait(first["id"])
client.start("support", "And for sale items?", conversation=chat)

for turn in client.conversation(chat)["turns"]:
    print(turn["input"], turn.get("output"))
client.delete_conversation(chat)  # once its latest turn has finished
```

Starting a turn while the latest one is running, paused or interrupted raises `ConversationBusy`. Its `run_id` is the run to finish first, and `paused` says whether that run waits for a decision.

- **Starting** makes an idempotency key if you give none, and retries a start whose answer was lost with the same key, so the run starts once.
- **Streams** reconnect from the last event received when a connection drops, and end when the run stops running. `stream.run` is then the run's status. Event types the client doesn't know are passed on; ignore those you don't need.
- **Text** adds up in `stream.texts`. A `text` event replaces the deltas of its message, so text isn't doubled after a reconnect.
- **Traces.** If OpenTelemetry is installed, each request carries the current span's `traceparent`, so the server's run joins your trace.
- **Safety.** The client follows no redirects, because it would send the token on with them. It refuses to send a token over plain HTTP, except to the local machine, unless you pass `allow_insecure=True`.
- **Errors** are exceptions: `NotFound` (no such run or conversation, or not yours to see), `Forbidden`, `Conflict` (such as a decision made twice), its subclass `ConversationBusy`, and `Unauthenticated`, all `LangbraidError`s.

For asyncio, `AsyncClient` has the same methods as coroutines, and `async for` over its streams:

```python
from langbraid import AsyncClient

async with AsyncClient(url, token=token) as client:
    run = await client.start("support", "My order hasn't arrived")
    async for event in client.events(run["id"]):
        ...
```

## Tests

```sh
python3 -m unittest discover -s tests -v
```

They include the shared stream examples in [spec/streams](../../spec/streams). `tests/scenario.py` runs against a real server; the Java `PythonClientTest` starts one and runs it.
