# Upgrading from 0.1.1

Change the version of `langbraid-bom` to 0.1.2. Runs that 0.1.0 and 0.1.1 stored can be read and resumed. Then do what applies to you:

1. **PostgreSQL:** if you want to [delete old runs](retention.md#postgresql), run the statement that `createIndexSql()` of your `PostgresRunStore` returns, once. 0.1.1 can use a table that has it.
2. **Ollama:** check that your agents fit their [budget](context.md#the-budget), which is now enforced.
3. **Before you deploy:** read [Going back](#rolling-upgrades-and-going-back). Going back is harder once runs use new features.

## What changes by itself

- **Ollama agents have a budget** of about 5,300 tokens by default. Before, Ollama cut off a longer conversation silently. Now tool results are shortened to fit, or the run ends with `Limit.CONTEXT`.
- **Cached tokens are reported separately.** Costs stay the same until you set [prices for them](providers.md#cached-tokens).
- **Waits that providers ask for are kept.** A `FallbackModel` passes over a model that has to wait, so another may answer more often.
- **Resuming with `allowingChangedAgent()`** no longer sends the reasoning that the earlier agent got. Providers could reject it.
- **MCP tools with side effects** pause the run with `OUTCOME_UNKNOWN` if the answer is lost or late. Before, the model saw an error, and could call them again.
- **MCP tool descriptions** are cut after 10,000 characters. If one of yours is longer, the agent's definition changes.
- **`langbraid-mcp` depends on `langbraid-server`**, which it needs to serve agents.

Nothing else is on until you ask for it: conversations, saved results, compaction, skills, tool policies, model limiters and tenants.

## What may need a code change

- A `switch` without `default` over `Limit` needs the case `CONTEXT`, and one over `ModelInfo.Capability` needs `TOOL_ADDITIONS`.
- Record patterns that take `Usage`, `Price`, `ModelInfo`, `ChatRequest` or `RunOptions` apart need the new components. The earlier constructors still work.
- A model interceptor that builds a `ChatRequest` with the earlier constructor drops `toolAdditions()`. Pass them on if the agent uses skills with tools.

## When you start to use new features

Adding [skills](skills.md) or a [content store](context.md#large-tool-results) changes an agent's definition. Runs that were paused before resume only with `allowingChangedAgent()`. Compactors, context policies and tool policies don't change it.

If you turn on tenants in a [server](server.md#tenants), runs that were started without one can't be reached through it any more.

## Rolling upgrades and going back

While 0.1.1 and 0.1.2 use one store, 0.1.1 may get a run that it doesn't understand. It then fails to read or resume it. It doesn't change the run, and 0.1.2 can still go on with it.

<!-- Keep everything about what 0.1.1 can read in this one list. -->

**0.1.1 can't read a run** that has any of these:

- a user, a tenant or a conversation. So it can't read any run that a 0.1.2 server started, because those have a user.
- cached tokens. Claude usually reports them, and OpenAI, Gemini and Hugging Face when a cache was used. The same goes for prices for cached tokens.
- a context budget (`context_assembled` in the journal). Every agent has one whose model reports its window, so always with Ollama.
- compaction, or a resume with a changed agent in 0.1.2
- skills, or results saved in a content store

**0.1.1 ignores** these, without an error:

- tenants, in what the server stores about its runs. Users with the same name in two tenants are the same user to a 0.1.1 server.
- markers of deleted idempotency keys. A 0.1.1 server can start a run again if a client repeats the key of a deleted one.

A run that uses none of this is stored exactly as 0.1.1 stores it.

So to upgrade without stopping:

1. Replace every 0.1.1 process, and use no new feature yet.
2. Until the last one is gone, make sure that a run is resumed by the version that started it. Only runs that use none of the above are safe either way. Runs with Ollama or on a server never are, and runs with any other provider may have cached tokens.
3. Then start to use tenants, deletion and the other new features.

To go back to 0.1.1, first finish or give up the paused runs that it can't read. Their records stay in the store until you use 0.1.2 again. Don't go back to a 0.1.1 server after you used tenants.
