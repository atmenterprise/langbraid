# v0.2.0 M0 prototypes

Throwaway prototypes for [v0.2.0 M0](../../docs/design/PLAN-v0.1.1.md#m0-decide-the-protocol). The results and decisions are in [M0-FINDINGS-v0.2.0.md](../../docs/design/M0-FINDINGS-v0.2.0.md). This project is not part of the main build and is never published. Remove it once M3 has its own server.

| Prototype | What it shows |
|---|---|
| `protocol/ProtocolSpike` | The M3 exit scenario over A2A 1.0 and over a small HTTP API of our own, against the same graph, with a comparison table |
| `mcp/McpToolsSpike` | A Java agent calling a Python, a Go and a Rust MCP tool over stdio |
| `mcp/ModernRevisionProbe` | Which MCP revisions each of the three servers supports |

## Requirements

- Java 21 and Maven
- [uv](https://docs.astral.sh/uv/) for the Python tool
- Go 1.25, or Docker, for the Go tool
- Rust 1.85 or later for the Rust tool

## Build

From the repository root, install LangBraid, then build the tools:

```shell
mvn -q install -DskipTests
cd spikes/v0.2.0-m0

# Go, with a local toolchain:
(cd mcp-tools/go && go build -o bin/go-tools .)
# or with Docker, for macOS on Intel (set GOARCH=arm64 on Apple silicon):
docker run --rm -v "$PWD/mcp-tools/go":/src -w /src -e GOOS=darwin -e GOARCH=amd64 \
    -e CGO_ENABLED=0 golang:1.25 go build -o bin/go-tools .

(cd mcp-tools/rust && cargo build --release)
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
```

The Python tool needs no build: `uv run --script` reads its dependencies from the file.

## Run

From `spikes/v0.2.0-m0`:

```shell
CP=target/classes:$(cat target/cp.txt)
java -cp "$CP" uk.appsthatmatter.langbraid.spikes.protocol.ProtocolSpike
java -cp "$CP" uk.appsthatmatter.langbraid.spikes.mcp.McpToolsSpike
java -cp "$CP" uk.appsthatmatter.langbraid.spikes.mcp.ModernRevisionProbe
```

All three use a scripted model, so they need no credentials and give the same results every time.
