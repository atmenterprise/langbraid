# Limits and resilience

Limits end a run that goes on for too long. Tool policies and model limiters keep one slow or broken service from holding up everything else.

| Setting | For | Default |
|---|---|---|
| `limits(...)` | A run: model calls, time, cost, depth of nested runs | 20 model calls, 10 minutes, depth 3, no cost limit |
| `retryPolicy(...)` | Model calls that fail for the moment | 3 attempts, with waits of 1 and 2 seconds |
| `toolPolicy(...)` | One tool: timeout, calls at once, circuit breaker, cache | Nothing |
| `ModelLimiter` | Models: requests, tokens and calls at once | Nothing |
| `maxParallelBranches(...)` | Branches of a graph that run at once | No limit |

None of these are part of an agent's definition, so you can change them while runs are paused.

Everything here except the run's own limits is kept in memory, in one process. Two processes each have their own counts, so share a provider's rate limit between them yourself.

## Tool policies

```java
Agent.builder("researcher")
        .model(model)
        .tools(search, sendMail)
        .toolPolicy("search", ToolPolicy.none()
                .withTimeout(Duration.ofSeconds(20))
                .withMaxConcurrentCalls(5)
                .withCircuitBreaker(3, Duration.ofMinutes(1))
                .withCache(500, Duration.ofMinutes(10)))
        .toolPolicy("send_mail", ToolPolicy.none().withTimeout(Duration.ofSeconds(30)))
        .build();
```

**Timeout.** What happens next depends on the tool's effect:

- After a `READ_ONLY` or `IDEMPOTENT` tool, the model is told, and can try something else.
- After a `SIDE_EFFECT` tool, nobody knows whether it took effect. The run pauses, as below.

The tool is interrupted, but Java can't force it to stop, so it may still be working. A tool with a timeout runs on a thread of its own, and doesn't see the caller's thread-locals. An agent or graph that is used as a tool can't have a timeout: set `maxDuration` in its limits.

**Calls at once.** The number is for all runs of this agent object together. Further calls wait, and the wait counts towards their run's `maxDuration`.

**Circuit breaker.** After this many failures in a row, calls fail at once for the given time, and the model is told. Then one call is let through as a trial. Only exceptions and timeouts count as failures.

**Cache.** Only for `READ_ONLY` tools. Errors are never cached. A result is used again only for the same user and the same tenant, so **nothing is cached for a run without both**.

## Unknown outcomes

Sometimes nobody can say whether a call took effect: the process ended, the call timed out, or the connection was lost. A `SIDE_EFFECT` tool is then never repeated by itself. The run pauses with `RunResult.AwaitingDecision`, and the pending call's reason is `OUTCOME_UNKNOWN`. Approve to run it again, or reject if it already took effect.

Your own tools can say so too. Throw `OutcomeUnknownException` if a request may have arrived:

```java
Tool pay = Tools.of("pay", "Pays an invoice.", Invoice.class, ToolEffect.SIDE_EFFECT,
        (invoice, context) -> {
            try {
                return bank.pay(invoice);
            } catch (SocketTimeoutException e) {
                throw new OutcomeUnknownException("The bank didn't answer", e);
            }
        });
```

Any other exception tells the model that the call failed, and it may try again. If the system behind a tool accepts an idempotency key, pass it `context.idempotencyKey()` and declare the tool `IDEMPOTENT`. Then it can be repeated without asking.

## Model limiters

```java
ModelLimiter limiter = ModelLimiter.builder()
        .requests(50, Duration.ofMinutes(1))
        .tokens(40_000, Duration.ofMinutes(1))
        .maxConcurrentCalls(4)
        .build();

ChatModel limited = limiter.limit(model);
```

Use one limiter for all models that share a provider's limit, and give the limited models to your agents. Calls wait until there is room. The wait counts towards the run's `maxDuration`, and `maxWait` can make it shorter.

- A request that is larger than the whole token limit fails.
- Counting tokens isn't limited.
- With a `FallbackModel`, limit each model inside it, and set `maxWait` so that a call moves on to the next model instead of waiting for long. Limiting the `FallbackModel` itself is refused.

## When a provider asks for a wait

Providers can say how long to wait after a rate limit. LangBraid waits at least that long before it tries again. If the run hasn't got enough time left, the call fails at once.

A `FallbackModel` passes over a model whose provider asked for a wait, while another is ready sooner. When every model failed, it waits only for the one that is ready first. So after a rate limit, more calls may go to the second model than before 0.1.2. See [Fallback models](providers.md#fallback-models).

## Parallel branches

```java
Graph.builder("report", Report.class)
        .maxParallelBranches(3)
```

Further branches wait for a free place, and the wait counts towards the graph's `maxDuration`. Changing the number doesn't affect paused runs.
