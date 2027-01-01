# MCP

`langbraid-mcp` lets agents call the tools of [MCP](https://modelcontextprotocol.io) servers, through the official MCP Java SDK. A server can be written in any language: [examples/mcp-tools](../../examples/mcp-tools) has tools in Python, Go and Rust, which CI calls from a Java agent.

```xml
<dependency>
    <groupId>uk.appsthatmatter.langbraid</groupId>
    <artifactId>langbraid-mcp</artifactId>
</dependency>
```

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
