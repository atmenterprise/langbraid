# MCP

`langbraid-mcp` lets agents call the tools of [MCP](https://modelcontextprotocol.io) servers, through the official MCP Java SDK. A server can be written in any language: [examples/mcp-tools](../../examples/mcp-tools) has tools in Python, Go and Rust, which CI calls from a Java agent. It can also [offer agents and graphs to MCP hosts](#offering-agents-to-mcp-hosts).

```xml
<dependency>
    <groupId>uk.appsthatmatter.langbraid</groupId>
    <artifactId>langbraid-mcp</artifactId>
</dependency>
```

This also brings in `langbraid-server`, which `McpServer` is built on.

```java
try (McpServers mcp = McpServers.builder()
        .stdio("files", "uvx", "my-file-server")
        .http("tickets", URI.create("https://tickets.example.com/mcp"))
        .allow("tickets", "search_tickets", "get_ticket", "close_ticket")
        .rate("tickets", "search_tickets", ToolEffect.READ_ONLY)
        .rate("tickets", "get_ticket", ToolEffect.READ_ONLY)
        .build()) {
    Agent<String> agent = Agent.builder("support")
            .model(model)
            .tools(mcp.tools("tickets"))
            .requireApproval("close_ticket")
            .build();
}
```

A server added with `stdio` is started as a child process, and stopped when `McpServers` is closed. A server added with `http` is reached over streamable HTTP. Each server is connected when its tools are first asked for.

If an HTTP server needs a credential, give the whole `Authorization` header:

```java
.http("tickets", URI.create("https://tickets.example.com/mcp"))
.authorization("tickets", "Bearer " + System.getenv("TICKETS_TOKEN"))
```

It is sent with every request to that server and nowhere else: redirects are not followed. The server must use `https`, or be on the same machine, such as `http://localhost:8080/mcp`. The value is kept out of journals, logs and errors, and replaced by `[redacted]` if the server repeats it.

The parts of a header such as `Custom env="production", token="..."` are replaced too, wherever they appear. In doubt, a part counts as a secret. A part is left alone if it has fewer than 8 characters, or if it has fewer than 16, looks like an ordinary word, and its name doesn't suggest a secret. So the word `production` stays in the server's results and schemas. If a tool's schema had to be changed, a warning is logged.

A secret in the query of a server's address is hidden in the same way: a value of 8 or more characters if its name suggests a secret, such as `api_key`, and otherwise one of 16 or more that doesn't look like words. Errors never show the query.

A whole credential that is only a short word or number, such as `Bearer dev`, is replaced in results, but not in field names or in what the MCP SDK logs, since the protocol may use the same word. Don't use such credentials outside development.

## Credentials for each tenant

If tenants have their own credentials, give a function. It gets the run's context, with the tenant and user set by `RunOptions`:

```java
McpServers mcp = McpServers.builder()
        .http("tickets", URI.create("https://tickets.example.com/mcp"))
        .authorization("tickets", run -> "Bearer " + tokens.forTenant(run.tenant()))
        .allow("tickets", "search_tickets")
        .build();

Agent<String> agent = Agent.builder("support")
        .model(model)
        .toolProvider(mcp.toolProvider("tickets"))
        .build();

agent.run("Any news?", RunOptions.defaults().withTenant("acme"));
```

- **Separate connections.** An HTTP server is connected to separately for each tenant and each credential, so tenants never share a session, even if they have the same credential. Users of a tenant may have their own credentials, and then have their own connections. A server started with `stdio` is one process, shared by all tenants.
- **No fallback.** A run without a tenant, or for which the function returns null, fails.
- **New credentials.** The function is called each time a run needs the server, so it should be quick. When it returns a new value, a new connection is opened, and the old one is closed once it is unused.
- **Limits.** At most 100 HTTP connections are open, or what `maxConnections` sets. One that is unused for 10 minutes, or `idleTimeout`, is closed.

### OAuth

`OAuthClient` gets access tokens with a client's own credentials, the `client_credentials` grant:

```java
.oauth("tickets", OAuthClient.of(
        URI.create("https://login.example.com/token"), "support-agent", clientSecret)
        .withScopes("tickets.read"))
```

A token is kept in memory and replaced shortly before it expires. If the server refuses one with HTTP 401, the request is sent once more with a new one. `oauth` also takes a function, for a client per tenant. The token endpoint must use `https`, or be on the same machine.

Flows where a person signs in with a browser aren't supported. An application that has its users' tokens can give them with `authorization` and a function.

## Which tools an agent gets

- **Only allowed tools.** `allow(server, tools...)` names the tools agents may call. Other tools of the server are never offered. Asking for a server's tools fails if an allowed tool is missing.
- **Side effects unless rated.** Every MCP tool is a `SIDE_EFFECT`, so a run that crashed while it was running asks a person before running it again. `rate(server, tool, effect)` gives a tool the application's rating. What a server says about its own tools, such as a read-only hint, changes nothing.
- **The server's description and schema.** The model sees the description and input schema the server gives. A description is cut after 10,000 characters. They are part of the agent's definition, so if either changes while a run is paused, the run resumes only with `RunOptions.defaults().allowingChangedAgent()`.

**What a server writes is untrusted.** Its descriptions and results go to the model, and can contain text that tries to instruct it. LangBraid can't tell. So allow only the tools you need, and keep `requireApproval` on every tool whose effect matters, also those from elsewhere that the same agent has. Descriptions, schemas and results also take space in the agent's [context budget](context.md).

`callMeta(supplier)` adds fields to the `_meta` of every tool call, asked for on the thread that calls the tool. To put a tool's own spans in the agent's trace, pass the trace as the MCP specification describes:

```java
.callMeta(() -> TraceContext.inject(openTelemetry))
```

[examples/telemetry/word_tool.py](../../examples/telemetry/word_tool.py) is a Python tool that reads it.

`mcp.tools(server)` lists the tools once. Use `toolProvider(server)` with `AgentBuilder.toolProvider` to list them again when each run starts.

A result that the server marks as an error is reported to the model as one. Text content is passed on; other content is described by its type, such as `[image content]`.

If two servers have a tool with the same name, give one a prefix. `allow` and `rate` take the server's own names; `requireApproval` and the model use the names with the prefix:

```java
.prefix("tickets", "tickets_")
.allow("tickets", "search")     // tickets_search
```

## Resources and prompts

Agents can also read a server's resources and get its prompts, if the application allows them:

```java
.allowResource("handbook", "docs://refunds", "The refund policy")
.allowPrompts("handbook", "review")
```

`mcp.tools("handbook")` then also has the tools `read_resource`, which reads only these exact URIs, and `prompt_review`. Both are `READ_ONLY`. Text over 100,000 characters, or what `maxTextLength` sets, is cut.

Application code can read them as plain strings, with `mcp.resource("handbook", "docs://refunds")` and `mcp.prompt("handbook", "review", Map.of("language", "Java"))`. They fail if the text is too long, or isn't text. What a server writes reaches a model only as descriptions and results of tools. If you use a resource or prompt as an agent's instructions, the server decides what the agent is told, so do that only with a server you trust.

## Lost connections

A lost connection or an expired session is opened again when the server is next needed. A connection that was unused for a while is checked first. `mcp.check(server)` checks one now, for example for a health endpoint.

- A call that certainly never reached the tool is sent again: the server couldn't be reached, or it answered HTTP 404 because it no longer knew the session.
- A call whose answer was lost is sent again once if the tool is rated `READ_ONLY` or `IDEMPOTENT`. If it timed out, it isn't.
- If a call to any other tool lost its answer, timed out, or failed with HTTP 500 or above, the run pauses with `OUTCOME_UNKNOWN`, as after a crash. Approve to call the tool again, or reject if it already took effect. The reason, such as a timeout, isn't part of the pending decision, but an observer sees it.
- A call that the server refused, for example with HTTP 400 or 429, is an error that the model sees. A side effect isn't sent again. After HTTP 400 the connection is checked before it is used again, since some servers answer that for a session they don't know.

A call to an `IDEMPOTENT` tool has the field `uk.appsthatmatter.langbraid/idempotency-key` in its `_meta`, with the same value when the call is sent again. Give a tool that rating only if the server uses that value, or if the same call has no further effect anyway.

A run keeps the tools it started with. If the server's list changes, runs that start later see the new one, with `toolProvider`.

## Protocol revisions

The client speaks MCP `2026-07-28` with servers that support it, and otherwise the revision the server offers, such as `2025-11-25`. `mcp.protocolVersion(server)` says which was agreed.

## Timeouts

Each request to a server may take 60 seconds, or what `timeout(Duration)` sets. A run also waits that long for a free connection if all are in use.

## Offering agents to MCP hosts

`McpServer` offers an application's agents and graphs as MCP tools, over streamable HTTP. Any MCP host can then start them:

```java
McpServer server = McpServer.builder()
        .agent(support, "Answers questions about orders")
        .graph(orders, "Places an order")
        .authenticator(Authenticator.bearer(tokens::userFor))
        .store(store)
        .bind("0.0.0.0", 8081)
        .start();                       // http://<host>:8081/mcp
```

[McpServerExample](../../examples/README.md#an-agent-served-over-mcp) serves an agent, and runs without a model provider.

`McpServer.of(agent)` is short for one. Each tool has the agent's or graph's name. An agent's tool takes `input`, a string. A graph's takes the fields of its state. Results are text, and the same as structured content: the `runId`, the `status`, and the `output`, the `pending` calls or the `limit`.

A call returns when the run has finished, waits for a decision, or has run for 50 seconds, or what `maxWait` sets. The server has two more tools:

- `continue_run` takes a `runId`. It waits for the run and returns its result, or what it waits for. With `resume: true` it goes on with a run that was `interrupted` because its server stopped.
- `cancel_run` stops a run that is running.

A run that failed, reached a limit or was cancelled is a tool error. Why it failed is in the log and the run record, not in the answer.

### Who can do what

The rules are those of [`langbraid-server`](server.md#who-can-do-what), with the same `Authenticator` and `RunAccess`:

- **Every request is authenticated.** There are no MCP sessions, so there is no session ID that could stand for a user. Without an authenticator, the server only starts when bound to the local machine, and every request is made by the user `local`.
- **Runs belong to the user who started them.** To other users, a run doesn't exist. `RunAccess` can change that. If users belong to [tenants](server.md#tenants), use `Authenticator.bearerCallers`.
- **Host and Origin are checked**, so that web pages can't reach a local server through the user's browser. A server bound to the local machine only answers to names such as `localhost`. Behind a proxy, add its name with `allowedHosts`. Requests from a web origin are refused unless `allowedOrigins` has it. Pages of those origins can call the server from a browser.
- **Requests over 1 MiB are refused.** Use a proxy for TLS and rate limits.

### Approvals

By default, hosts can't decide on calls that wait for approval. The host is told what the run waits for, and someone decides in the application. Afterwards `continue_run` returns the result.

`acceptDecisions()` lets `continue_run` take decisions:

```json
{"runId": "...", "decisions": [{"callId": "3", "outcome": "approve"}]}
```

`outcome` is `approve`, `reject` or `replace_arguments`. The decision is recorded as made by the authenticated user.

**The host's model can then approve calls itself.** The tool tells it to ask the user, but nothing makes it, and the server can't tell the difference. Turn this on only for hosts that ask their user before each call of `continue_run`, or where a model's approval is good enough. `RunAccess.canDecide` limits which users may decide, for example only someone other than the run's owner.

### Disconnects, retries and restarts

- **A run goes on when its host disconnects** or cancels its request. Only `cancel_run` stops it.
- **Retries.** A host that sends the field `uk.appsthatmatter.langbraid/idempotency-key` in a call's `_meta` can send the call again: the same key from the same user returns the same run. Without it, each call starts a run. `McpServers` sends the field for tools rated `IDEMPOTENT`. A decision that is sent twice counts once, and the second is an error.
- **Restarts.** With a durable `store`, such as the one the agents use, hosts can go on with their runs on a new server.
- **Old runs** are deleted with `server.retention()`. See [Deleting old data](retention.md#runs-that-a-server-started).
- **One server per store.** A server only knows which runs it is running itself. While something else runs a run, such as a `LangbraidServer` on the same store, `continue_run` says that it is `interrupted`. Don't resume it then.

Each tool says that it isn't read-only and may be destructive, so hosts that go by such hints ask before calling it. Serving over `stdio` isn't supported.
