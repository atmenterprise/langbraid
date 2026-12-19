# LangBraid v0.1.2 plan

Status: draft, 2026-12-19. Follows [PLAN-v0.1.1.md](PLAN-v0.1.1.md), whose `langbraid-mcp` module this plan extends. Architecture and rules are in [PLAN.md](PLAN.md).

**Theme: agent-native at scale.** A team can give agents skills, retrieval, memory, many tools and MCP servers, keep each model call's context within a budget, and still explain, pause and resume every run.

## Positioning

LangBraid is an agent framework, not a data pipeline or ETL engine. "At scale" here means:

- many runs at the same time, across processes;
- long conversations that outgrow a model's context;
- tool and retrieval results that are too large to send whole;
- hundreds of tools, many skills and several MCP servers available to one agent.

Other frameworks offer RAG, skills, memory and MCP. LangBraid's difference is the rule it already follows for tools: **every decision about what the model sees is journalled, can be explained afterwards and survives a resume.** Each context section, skill load, retrieval, memory read and compaction is a journal entry, and the run record shows it.

## Scope

| Area | Included |
|---|---|
| Context engineering | Context budget per model call, references for large tool results, compaction in segments, context in the run record |
| Skills | Skill type, skill folders, loading on demand, skills in the fingerprint |
| MCP | Resources and prompts, shared connections, list changes, OAuth, LangBraid agents served over MCP |
| Tool calls at scale | Per-call tool selection, concurrency and rate limits, timeouts, result cache |
| Retrieval | `Retriever` and `EmbeddingModel` interfaces, pgvector adapter, retrieval as evidence |
| Memory | `MemoryStore` interface with an in-memory and a Postgres store, used through tools |
| Runtime | Faster Postgres journal, segment-based resume, retention, benchmarks |

**Not included:** ETL or bulk data processing, document loaders beyond plain text and Markdown, adapters for many vector databases, a hosted service, automatic prompt optimisation.

## A complete agent

```java
McpServers mcp = McpServers.builder()
        .http("tickets", URI.create("https://mcp.example.com/tickets"))
        .allow("tickets", "search_tickets", "get_ticket")
        .build();

Agent<String> support = Agent.builder("support")
        .model(model)
        .instructions("Answer customer questions. Cite the documents you use.")
        .skills(Skills.fromDirectory(Path.of("skills")))
        .retriever("search_docs", PgVectorRetriever.of(dataSource, embeddings))
        .tools(mcp.tools("tickets"))
        .memory(PostgresMemoryStore.of(dataSource))
        .context(ContextPolicy.budget(60_000)
                .previewToolResults(2_000)
                .compactAt(0.8))
        .store(new PostgresRunStore(dataSource))
        .build();
```

The names are working names. The public API is settled in M0.

## Context engineering

### Context budget

The context for each model call is built from named sections: instructions, skill catalogue, loaded skills, tools, retrieved text, memory, and conversation history.

- `ContextPolicy` sets a token budget for the whole call and, optionally, for each section.
- Before each model call, the engine counts each section's tokens. It uses the provider's counting API where one exists and a documented estimate otherwise.
- When the budget would be exceeded, the policy acts in a fixed order: shorten tool-result previews, drop retrieved text with the lowest scores, then compact. It never silently drops instructions or the latest user message. If those alone exceed the budget, the run stops with `Limit.CONTEXT`.
- A new journal event, `ContextAssembled`, records each section's token count and what was shortened or dropped.

### Large tool results

`ToolOutput.content` is a single string today, so a large result goes into the conversation and the journal in full.

- A `ContentStore` keeps results above a size threshold: in memory, on the filesystem or in Postgres.
- The model receives a preview (the first N tokens, or a summary the tool supplies) and a reference.
- A built-in `READ_ONLY` tool, `read_result(ref, offset, length)`, lets the model read more on demand.
- The journal stores the reference, size and SHA-256 hash, not the content. Resuming checks the hash, and a missing or changed result fails clearly instead of returning different data.
- Redaction and retention apply to stored results as they do to journals.

### Compaction in segments

PLAN.md section 4.3 requires conversations to be append-only, because newer models can reject reasoning if anything before it was edited. Compaction follows that rule by **starting a new segment** rather than editing the old one:

1. When the context reaches `compactAt` of the budget, a summarising model call runs. It is journalled like any other model call.
2. A `SegmentStarted` event records the summary, the messages kept verbatim (the last N turns and any unanswered tool calls) and the sequence number where the earlier segment ended.
3. The next model call starts a new conversation: instructions, the summary, then the kept messages. Earlier provider reasoning is dropped, as PLAN.md already allows.

Resuming reads from the latest `SegmentStarted` onward, so a long run resumes as quickly as a short one. Run records show every segment, with links to the one before.

The application can supply its own `Compactor`, for example one that keeps certain facts. The default keeps tool calls that are awaiting a decision and never summarises them.

### Context in the run record

For each model call, the run record shows each section, its token count, which skills, retrieved chunks and memories were included, and what the policy shortened or dropped. `RunTimeline` adds one line per model call with these counts. This lets a reviewer answer: "What did the model know when it made this decision?"

## Skills

A skill is a named bundle of instructions, tools and resources that the agent loads only when it needs it.

```java
Skill refunds = Skill.builder("refunds")
        .description("Rules and tools for issuing refunds.")
        .instructions(Path.of("skills/refunds/SKILL.md"))
        .tools(issueRefund, lookupOrder)
        .resources(Path.of("skills/refunds/policy.md"))
        .build();
```

- **Loading on demand.** The model sees only each skill's name and description. A built-in `load_skill` tool adds the skill's instructions to the conversation as a new message, so the conversation stays append-only. Resources are read through `read_result`.
- **Skill folders.** `Skills.fromDirectory` reads folders containing a `SKILL.md` file with name and description front matter, so skills can be shared with other tools that use this layout. Scripts in a skill folder are never run unless the application registers them as tools.
- **Tools from skills.** A skill's tools take effect when it is loaded. Changing the tool list mid-conversation may conflict with provider reasoning rules, so M0 tests each provider. If a provider rejects it, loading a skill with tools starts a new segment.
- **Fingerprint.** The skill catalogue (names, descriptions, content hashes) is part of the agent's fingerprint. Loading a skill is a journal entry (`SkillLoaded`), not a change to the agent, so it never raises `ChangedAgentException`. Changing a skill's files does, unless the application allows it.
- **Effects and approval.** A skill's tools keep their own `ToolEffect` and approval rules. Loading a skill can't lower them.

## MCP

[PLAN-v0.1.1.md](PLAN-v0.1.1.md) adds `langbraid-mcp` with allow-listed tools that are `SIDE_EFFECT` by default. This plan extends it.

| Feature | Detail |
|---|---|
| Resources | MCP resources can be read through `read_result` or added as a context section |
| Prompts | MCP prompts can supply skill instructions |
| Shared connections | One session per server, shared by all agents in the process, with reconnection, timeouts and health checks |
| List changes | Tool lists are cached and refreshed when the server reports a change. A run keeps the list it started with. A changed tool still needs permission to resume, as already planned. |
| Authorisation | OAuth for HTTP servers. Per-tenant credentials come from `RunContext` and never appear in journals. |
| Serving | `McpServer.of(agent)` exposes a LangBraid agent or graph as an MCP tool, so other MCP hosts can call it. A run that pauses for approval returns its run ID and can be resumed through a second tool. |
| Telemetry | Trace context goes to MCP servers that support it, as already planned |

MCP tool descriptions and resources are untrusted text. They count against the context budget and are recorded in the run record like any other tool result.

## Tool calls at scale

- **Per-call selection.** A `ToolSelector` picks which of the agent's tools to offer each model call, for example by matching the latest message against tool descriptions. The full set stays fixed for the run and in the fingerprint. The selection is journalled. It is subject to the same provider test as skill tools.
- **Concurrency limits.** Each tool call and parallel branch currently gets its own virtual thread with no limit (`ToolRunner`, `GraphRun`). Tools gain an optional maximum number of concurrent calls per process, and graphs a maximum number of concurrent branches.
- **Rate limits for models.** A `ModelLimiter` wraps a `ChatModel` with request and token limits per minute and a concurrency limit, and honours the provider's retry-after header. Waiting for a limit counts against `maxDuration` but not against retries.
- **Timeouts.** Each tool can have a timeout. A call that times out returns an error to the model, and its thread is interrupted.
- **Circuit breaker.** After repeated failures, an MCP server or tool is reported as unavailable for a cooling-off period instead of being called again.
- **Result cache.** `READ_ONLY` tools can opt into a cache keyed by tool name, tool version and arguments. A cache hit is journalled with the original call it came from.

## Retrieval

PLAN.md lists a retrieval pipeline as a non-goal for v0.1.0, with search supplied by the application as a tool. This plan adds the smallest set of interfaces that lets retrieval be recorded as evidence. It still doesn't add a document-processing pipeline.

```java
public interface Retriever {
    List<Document> retrieve(Query query, RunContext context);
}

public interface EmbeddingModel {
    List<float[]> embed(List<String> texts);
}
```

- `Document` has text, a score, a source (`ToolOutput.Source` extended with a chunk ID and position) and metadata.
- A retriever can be offered **as a tool** that the model calls, or **as context** added before each model call from the latest user message. Both use the same journal event, `Retrieved`, which records the query, the chunk IDs, their scores and which were included in context.
- **Citations.** When the answer cites a chunk, the run record links the answer to the chunk. The run graph can show "this answer came from these chunks".
- **Providers.** OpenAI, Gemini, Ollama and Hugging Face implement `EmbeddingModel` in their existing modules.
- **pgvector.** A new module, `langbraid-pgvector`, provides a retriever and a simple indexer for text and Markdown, chunked by headings and size. Other vector databases implement `Retriever` in their own projects.
- Retrieved text is untrusted, as PLAN.md section 8 already says.

## Memory

- `MemoryStore` keeps facts between runs, scoped by user, agent or tenant from `RunContext`. Stores are provided in memory and in Postgres (`PostgresMemoryStore`).
- The model uses memory through built-in tools: `recall` (`READ_ONLY`) and `remember` (`IDEMPOTENT`, keyed by the call's idempotency key). An application can require approval for `remember`.
- Memories can also be added as a context section, chosen by a retriever.
- Each read and write is journalled, with the memory IDs, so a run record shows which memories influenced the run.
- The application controls retention and deletion. Memory content follows the same redaction rules as journals.

## Runtime at scale

| Change | Why |
|---|---|
| `PostgresRunStore.append` checks the last sequence number through the primary-key index instead of `count(*)` | Each append currently scans every earlier row of the run, so long runs get slower with every write |
| `RunJournal` writes events that belong together, such as a tool's start and the call's events, in one append | Fewer round trips per model call |
| `RunStore.read(run, fromSequence)`, with a default method that keeps existing stores working | Resuming reads from the latest segment, not the whole journal |
| `RunStore.delete(run)` and a retention helper that deletes finished runs older than a given age | Journals currently grow forever |
| `langbraid-bench`, not published: JMH benchmarks and a load test | Measures appends, resume time, large tool results, 1,000 runs at once and 200 tools, and catches regressions in CI |

`RunStoreContract` gains tests for `read(run, fromSequence)`, `delete` and the new events. Existing stores keep working without changes.

## Journal and record changes

New journal events: `ContextAssembled`, `SegmentStarted`, `SkillLoaded`, `ToolOutputStored`, `Retrieved`, `MemoryRead`, `MemoryWritten`, `ToolsSelected` and `CacheHit`. Each is added to the run record schema in `spec/`, with examples. Readers written for earlier records must still work, because records only gain new optional fields and event types.

## Changes to PLAN.md

- Section 1, non-goals: retrieval stays a v0.1.0 non-goal, with a pointer to this plan's small interfaces. Document loaders and vector database adapters remain non-goals.
- Section 4.3: compaction is done by starting a new segment, as described above.
- Section 6: add `langbraid-pgvector` and `langbraid-bench`.
- Section 10: link this plan, and remove context compaction from the "later" list.

## Milestones

### M0: Decide the hard parts

- Test, on each provider, whether tools can be added between model calls while keeping earlier reasoning
- Choose how tokens are counted for each provider, and how far estimates may differ from real counts
- Settle the public API for context policy, skills, retrieval and memory with three example agents
- Fix the Postgres append, and set up `langbraid-bench` to record the starting point

**Exit:** a written decision on tool changes and token counting for each provider, and benchmark results from before any other change.

### M1: Context

- Context budget, `ContextAssembled`, large tool results with `read_result`, context in the run record

**Exit:** an agent receives a 5 MB tool result, the model sees only the preview and reads two parts of it, and the journal holds the reference, not the content. The run record shows each section's token count for every model call.

### M2: Compaction and runtime

- Compaction in segments, `read(run, fromSequence)`, retention, grouped appends

**Exit:** a run with 500 model calls stays within its budget, is killed at every journal write, and resumes each time without repeating a model call. Resuming it takes no longer than resuming a 10-call run.

### M3: Skills, tools and MCP

- Skills and skill folders, tool selection, concurrency and rate limits, timeouts, result cache
- MCP resources, prompts, shared connections, OAuth and serving agents over MCP

**Exit:** an agent with 50 skills and 200 tools answers a test set with no more context than one with 10 tools, and the run record shows which skills were loaded and why. Another MCP host calls a LangBraid agent that pauses for approval and resumes.

### M4: Retrieval and memory

- `Retriever`, `EmbeddingModel`, `langbraid-pgvector`, citations in the run record, `MemoryStore`

**Exit:** for a test question, the run record alone shows which chunks and memories were used and which chunk each cited sentence came from.

### M5: Load and release

- Load tests, guides for context, skills, MCP, retrieval and memory, and examples

**Exit:** all release criteria pass.

## Release criteria

- [ ] Agents and stored runs from earlier releases work without changes, or a tested migration is provided.
- [ ] Earlier run record readers still work with new records.
- [ ] All crash tests pass with compaction, skill loading, stored tool results, retrieval and memory.
- [ ] 1,000 concurrent runs against the scripted model and Postgres complete with no lost or duplicated journal entries.
- [ ] Appending to a run with 10,000 entries is no slower than appending to a new run, within the benchmark's noise.
- [ ] No tool result above the threshold appears in a journal or log.
- [ ] Skill folders, MCP resources and retrieved text have had a prompt-injection review.

**If the release is too large,** move retrieval and memory (M4) to the next release. Context, compaction, skills and MCP are what support the positioning.

## Risks

| Risk | Response |
|---|---|
| The release reads as "LangChain in Java" | Add interfaces and one reference adapter each, not integration lists. Market recorded context decisions, not features. |
| Providers reject tool changes mid-conversation | Decide in M0. Fall back to starting a new segment. |
| Token estimates are wrong and calls exceed the model's limit | Leave a safety margin, use provider counting where available, and retry once with a smaller context on a context-length error |
| Summaries lose facts the agent needed | Keep unanswered calls verbatim, let applications supply a `Compactor`, and keep every segment in the run record |
| Skills and MCP widen the prompt-injection surface | Tools keep their effect and approval rules, skill scripts never run automatically, and all such text is marked untrusted |
| Stored tool results outlive their journals, or the reverse | One retention policy covers both, and resume checks that references still exist |

## Open decisions

| Decision | Recommendation | Due |
|---|---|---|
| Skill folder format | Follow the common `SKILL.md` layout with name and description front matter, and document any differences | M0 |
| Token counting | Provider APIs where available, a documented estimate elsewhere, with a margin set in `ContextPolicy` | M0 |
| Where `ContentStore` lives | Interface and in-memory store in core, Postgres and filesystem stores beside `PostgresRunStore` | M1 |
| Default compaction model | The agent's own model, unless the application names a cheaper one | M2 |
| Memory scope | Tenant and user from `RunContext`, with no default sharing between them | M4 |
