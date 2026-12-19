# MCP tools in Python, Go and Rust

Three small MCP servers, each offering one tool over stdio. A Java agent calls them through
`langbraid-mcp`, and CI runs [`PolyglotToolsTest`](../../langbraid-mcp/src/test/java/uk/appsthatmatter/langbraid/mcp/PolyglotToolsTest.java)
against all three.

| Language | Tool | SDK |
|---|---|---|
| Python | `word_count` | [`mcp`](https://pypi.org/project/mcp/) 2.4.0 |
| Go | `sha256` | [`github.com/modelcontextprotocol/go-sdk`](https://github.com/modelcontextprotocol/go-sdk) v1.9.1 |
| Rust | `reverse` | [`rmcp`](https://crates.io/crates/rmcp) 3.16.0 |

Each tool says it only reads. LangBraid ignores that: a tool from an MCP server is a side
effect unless the application rates it otherwise.

## Build and run

```sh
# Python: uv fetches the SDK when the script starts.
uv run --script python/server.py

# Go
(cd go && go build -o bin/go-tools .)

# Rust
(cd rust && cargo build --release)
```

Then run the test from the repository root:

```sh
mvn -pl langbraid-mcp -am verify -Dtest=PolyglotToolsTest -Dsurefire.failIfNoSpecifiedTests=false
```

A tool that isn't built is skipped, unless `LANGBRAID_MCP_TOOLS=required` is set.

## Use one from an agent

```java
try (McpServers mcp = McpServers.builder()
        .stdio("rust", "examples/mcp-tools/rust/target/release/rust-tools")
        .allow("rust", "reverse")
        .rate("rust", "reverse", ToolEffect.READ_ONLY)
        .build()) {
    Agent<String> agent = Agent.builder("writer")
            .model(model)
            .tools(mcp.tools("rust"))
            .build();
    System.out.println(agent.call("Reverse the word 'braid'"));
}
```
