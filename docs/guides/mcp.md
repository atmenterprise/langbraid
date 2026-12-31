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

It is sent with every request to that server and nowhere else: redirects are not followed. The server must use `https`, or be on the same machine, such as `http://localhost:8080/mcp`. The value is kept out of journals and errors, and replaced by `[redacted]` if the server repeats it in a result. At debug level, the MCP SDK can still log the raw text of an HTTP error from the server.

## Which tools an agent gets

- **Only allowed tools.** `allow(server, tools...)` names the tools agents may call. Other tools of the server are never offered. Asking for a server's tools fails if an allowed tool is missing.
- **Side effects unless rated.** Every MCP tool is a `SIDE_EFFECT`, so a run that crashed while it was running asks a person before running it again. `rate(server, tool, effect)` gives a tool the application's rating. What a server says about its own tools, such as a read-only hint, changes nothing.
- **The server's description and schema.** The model sees the description and input schema the server gives. They are part of the agent's definition, so if either changes while a run is paused, the run resumes only with `RunOptions.defaults().allowingChangedAgent()`.

`callMeta(supplier)` adds fields to the `_meta` of every tool call, asked for on the thread that calls the tool. To put a tool's own spans in the agent's trace, pass the trace as the MCP specification describes:

```java
.callMeta(() -> TraceContext.inject(openTelemetry))
```

[examples/telemetry/word_tool.py](../../examples/telemetry/word_tool.py) is a Python tool that reads it.

`mcp.tools(server)` lists the tools once. Use `toolProvider(server)` with `AgentBuilder.toolProvider` to list them again when each run starts.

A result that the server marks as an error is reported to the model as one. Text content is passed on; other content is described by its type, such as `[image content]`.

## Protocol revisions

The client speaks MCP `2026-07-28` with servers that support it, and otherwise the revision the server offers, such as `2025-11-25`. `mcp.protocolVersion(server)` says which was agreed.

## Timeouts

Each request to a server may take 60 seconds, or what `timeout(Duration)` sets.
