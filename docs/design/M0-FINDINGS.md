# M0 findings

Date: 2026-12-14. Milestone: [v0.1.0 M0](PLAN-v0.1.0.md#m0-prove-the-risky-parts).

## Status

| Exit criterion | Status |
|---|---|
| Claude loop streams and completes a two-tool task | Passes against a local server. **Live run still needed** (no credentials were available). |
| Claude reasoning is returned correctly | Request content checked offline. **Only the live API can confirm it accepts the signatures.** |
| Ollama loop streams and completes a two-tool task | Passes with `qwen3:1.7b` on the second attempt: 8 model and tool calls, about 6 minutes on a laptop CPU. The first attempt gave a wrong answer (details below). |
| No provider types in the core | Passes. The build fails if the core gains any dependency other than SLF4J or Jackson. |
| Builds on Java 21 and 25 | Passes locally. The CI workflow has not run yet. |

To finish M0, run the Claude command in [examples/README.md](../../examples/README.md). The spikes were removed in M2; they are in the history at commit `afdaebf`.

## Decisions

**JSON library: Jackson 2, pinned to 2.21.10.** The Claude, OpenAI and Gemini SDKs all use Jackson 2, but ask for 2.19, 2.21 and 2.18. Without a pin, Maven chose 2.18, which is older than two of them want. The MCP SDK defaults to Jackson 3 and publishes a Jackson 2 module, which we should use in v0.2.0.

**Provider SDKs are suitable.** Checked in the published jars:

| SDK | Version | Java bytecode | Retries | Custom endpoint |
|---|---|---|---|---|
| Claude | 3.22.0 | 8 | `maxRetries(0)`, tested | `baseUrl`, tested |
| OpenAI | 5.3.0 | 8 | `maxRetries`, not tested | `baseUrl`, not tested |
| Gemini | 2.9.0 | 8 | `HttpRetryOptions.attempts`, not tested | `HttpOptions.baseUrl`, not tested |
| MCP | 2.2.1 | 17 | Not checked | Not checked |

Confirm in M5 that Gemini can be limited to one attempt. *Confirmed in M5: each request sets one attempt, and a test checks it.*

## What the spikes changed

1. **Conversations are append-only.** Newer Claude models tie reasoning to the instructions, tools and messages before it, and can reject a request if any of those changed. Tools are therefore fixed when a run starts. Tests compare consecutive requests as text.
2. **Any part can carry provider data.** Claude puts signatures on reasoning blocks, while Gemini can attach them to tool calls. A single opaque part type was not enough.
3. **An operation can have several causes.** The first draft had one `parentId`. A model call that follows two parallel tools is caused by both, so the run record now uses `causedBy`.
4. **A call sends a prefix of the conversation.** Because history is append-only, the record stores each message once and notes how many each call sent.
5. **Stop reasons can't be trusted as reported.** Ollama reports `stop` even when it asks for tools, so the adapter has to check for tool calls.
6. **Tool call IDs may be missing.** Ollama's documented response has none, so the adapter creates one when needed.

## Things to carry forward

- **Small models make poor contract tests.** In the first live run, `qwen3:1.7b` called both tools at once with `<nil>` as the warehouse ID, then gave up. The run record showed the cause immediately. Live tests need a capable model, or must judge the protocol separately from the answer.
- **Tool errors should say what to do next.** We changed the tool's error from "Unknown warehouse ID" to one that names the tool to call first.
- **Refusals are reported, not rerouted.** Claude can switch to another model on the server when it refuses. LangBraid leaves this off because changing models silently would break its own rules. Consider it as an explicit option.
- **Output limits matter.** Tool arguments may be incomplete when a response is cut off, so tools run only after a normal tool-call stop and after validation.

## Not done in M0

Cancellation, pausing, retries by LangBraid, redaction and event export exist only in the formats or the plan. The spikes are not a basis for M1 code.

## Ollama runs

1. The model called both tools at once and passed the text `<nil>` as the warehouse ID, then gave a wrong answer. Transport, streaming, tool calls and the run record all worked.
2. After the tool's error said what to do next ("Get the ID from find_warehouse, then try again"), the same mistake was followed by a correct retry: `find_warehouse` returned `W-7431`, `count_stock` returned `58 units`, and the answer was "There are 58 blue lamps in stock at the Leeds warehouse." The run record shows both parallel calls as the cause of the next model call.

Lesson for M1 and later: small local models need tool errors that say what to do next. LangBraid's own error texts do this, and they can be replaced through `Prompts`.
