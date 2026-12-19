# Server

`langbraid-server` serves an application's agents and graphs over HTTP, so that programs in any language can start runs, follow them, decide on the calls that wait for approval, and read run records. The API is described in [spec/server.openapi.json](../../spec/server.openapi.json), which a running server also serves at `/v1/openapi.json`. The [Python client](../../clients/python) uses it.

The agents and graphs run in the Java application. Clients never run agents themselves.

```xml
<dependency>
    <groupId>uk.appsthatmatter.langbraid</groupId>
    <artifactId>langbraid-server</artifactId>
</dependency>
```

```java
LangbraidServer server = LangbraidServer.builder()
        .graph(orders)
        .agent(support)
        .authenticator(Authenticator.bearer(tokens::userFor))
        .store(store)
        .bind("0.0.0.0", 8080)
        .start();
```

An agent's input is a string. A graph's input is its state, as a JSON object.

## Who can do what

**Authentication is the application's.** An `Authenticator` is given each request's method, path, headers and address, and returns the user who made it, or null. `Authenticator.bearer(...)` reads a bearer token and asks the application whose it is. `Authenticator.tokens(...)` accepts fixed tokens, for tests and small deployments.

Without an authenticator, the server only starts when bound to the local machine, for development. A request is then made by the user `local` if its `Host` header names the local machine, and refused otherwise, so a web page can't reach the server through a name of its own that points at 127.0.0.1.

**Requests with a body must be JSON.** POSTs need `Content-Type: application/json`, or they get 415. Browsers send that type to another site only after asking it first, which the server never allows, so other web pages can't act for a user whose browser can reach the server.

**Access is the application's too.** A `RunAccess` decides who may start runs of each agent or graph, and who may read, decide on, resume and cancel each run. By default, only the user who started a run may do anything with it.

- A user who may not read a run gets 404, the same as for a run that doesn't exist. They can't learn which runs there are.
- A user who may read a run, but not act on it, gets 403.

**Decisions are made by the authenticated user.** The server records the user who sent a decision as having made it. A `decidedBy` field in the body is ignored.

## Starting a run

```http
POST /v1/runs
Authorization: Bearer ...
Idempotency-Key: order-42

{"target": "orders", "input": {"item": "tea", "draft": "", "notes": []}}
```

The answer is the run, with status 201, and its URL in `Location`. Send an `Idempotency-Key` to retry safely. The same request with the same key returns the run the key started, with status 200, even after the server restarts. Keys belong to the user who sent them. Reusing a key for a different request gets 422.

`GET /v1/runs/{runId}` returns the run's status:

| Status | Means |
|---|---|
| `running` | A segment of the run is running in this server |
| `awaiting_decision` | Paused. `pending` lists the calls it waits for. |
| `completed`, `limit_reached`, `failed`, `cancelled` | Finished, with `output`, `limit` or `error` |
| `interrupted` | The server stopped while the run ran. `POST /v1/runs/{runId}/resume` continues it. |

`output` and `error` are captured values, as in the run record: `{"state": "recorded", "value": ...}`, or `redacted` or `not_recorded` with no value.

## Following a run

`GET /v1/runs/{runId}/events` streams the run's events as [server-sent events](https://html.spec.whatwg.org/multipage/server-sent-events.html), in the format of [run-event.schema.json](../../spec/run-event.schema.json). It ends with an `end` event when the run stops running: when it finishes, pauses for a decision, or the server stops. The `end` event's data is the run, as `GET /v1/runs/{runId}` returns it.

- **Reconnecting.** Every event has an ID. Send the last one received as `Last-Event-ID`, or as `?after=`, and the stream goes on after it. Nothing is repeated or lost.
- **Text.** Text and reasoning deltas are only kept until their message completes. Then a `text` event, or a `reasoning` event, holds the whole text. It replaces the deltas of the same `runId` and `operationId` that a client saw, so a client that reconnects late gets the text once.
- **Disconnecting never cancels a run.** `POST /v1/runs/{runId}/cancel` does.
- **Nested runs.** Events of agents and graphs that the run calls are in the same stream, with their own `runId`.

Clients must ignore event types they don't know. [spec/streams](../../spec/streams) has examples that every client must read correctly, including interrupted streams.

## Deciding

```http
POST /v1/runs/{runId}/decisions

{"decisions": [{"callId": "3", "outcome": "approve"}]}
```

`outcome` is `approve`, `reject` or `replace_arguments`, which needs `arguments`. A `reason` is optional; for a rejection, it is sent to the model. Decisions can be about calls of nested agents and graphs; each pending call says which one asked, in `askedBy`. Calls left undecided wait again. A decision about a call that isn't waiting, or a second decision about the same call, gets 409.

## Records

- `GET /v1/runs/{runId}/record`: the [run record](../../spec/run-record.schema.json)
- `GET /v1/runs/{runId}/timeline`: the run as text, for people
- `GET /v1/runs/{runId}/graph`: the run's calls and what caused them; `?format=mermaid` draws them

## Restarts

The server keeps who started each run, idempotency keys and events in its `store`, under run IDs starting with `langbraid-server/`. Use a durable store, such as the `PostgresRunStore` the agents use. Then, after a restart:

- clients can read and stream runs as before, with the same event IDs
- retried starts return the runs their keys started
- paused runs can be decided on
- runs that were running are `interrupted`, and can be resumed. Calls that finished aren't repeated, and a side effect whose outcome is unknown waits for a decision.

Without a store, the server keeps all this in memory.

## Traces

`runContext` runs each run segment in a context taken from the request that started it. With `langbraid-otel`, this puts a run in the trace of the client that started it, or of the client that decided on it:

```java
.runContext((request, segment) ->
        TraceContext.extract(openTelemetry, request.headers()).wrap(segment))
```

The Python client sends its current trace when OpenTelemetry is installed. See [Telemetry](telemetry.md#across-languages).

## Limits

- **Running runs.** At most 100 run segments run at once, unless `maxRunningRuns` says otherwise. Requests that would start another get 429.
- **One server process per store.** A server only knows which runs it is running itself. Two servers on one store could both resume the same run; the store's journal check would stop the second at its first write.
- **Requests.** Bodies over 1 MiB get 413. Put a reverse proxy in front for TLS, timeouts and rate limits.
- **The HTTP server** is the JDK's, with a virtual thread for each request.
