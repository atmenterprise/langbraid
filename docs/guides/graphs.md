# Graphs

A graph combines agents and steps in an order you declare in advance. Use one when the order matters and you want it checked, drawn and resumable. A single agent with tools doesn't need a graph.

```java
record Review(String topic, String draft, int attempts) {
    String prompt() { return "Write about " + topic; }
    Review withDraft(String text) { return new Review(topic, text, attempts + 1); }
    boolean accepted() { return draft.length() < 600; }
}

Graph<Review> graph = Graph.builder("review", Review.class)
        .agent("write", writer, Review::prompt, Review::withDraft)
        .step("check", ToolEffect.READ_ONLY, review -> check(review))
        .start("write")
        .edge("write", "check")
        .route("check", review -> review.accepted() ? Graph.END : "write", "write", Graph.END)
        .maxSteps(10)
        .build();

Review done = graph.call(new Review("archiving", "", 0));
```

`GraphExample` in `examples/` is a longer graph with parallel branches and approval.

## State

The state is a record. Its fields can have any type a tool's input can have: text, numbers, booleans, enums, records, lists of these, and `Optional` fields. It is stored as JSON in the journal after every step, so keep it small and don't put secrets in it.

Each step receives the state and returns a new one. Nothing is merged for you.

## Nodes

| Node | Added with | Runs |
|---|---|---|
| Step | `step(name, effect, function)` | Your function. Pass `(state, context) -> ...` to get an idempotency key from `context`. |
| Agent | `agent(name, agent, input, output)` | An agent. `input` makes its prompt from the state, and `output` makes the next state from its answer. |
| Parallel | `parallel(name, join, branches...)` | Each branch on its own virtual thread, then `join` |

Node names use letters, digits, `_` and `-`, start with a letter, and can't be `END`.

An agent's run is stored as a run called by the graph's run, in the graph's store, and reported to the graph's observer. The agent's own store and observer are not used. Its usage counts towards the graph's limits.

## Edges and routes

Every node needs exactly one way out:

- `edge(from, to)` always goes to `to`.
- `route(from, route, targets...)` chooses from the new state. List every target it can choose. Any other choice fails the run.

Use `Graph.END` as a target to end the graph. `build()` fails if a target doesn't exist, a node has no way out, a node can never be reached, or the graph has a loop but no `maxSteps`. A run that takes more than `maxSteps` steps ends with `RunResult.LimitReached` and `Limit.STEPS`.

## Parallel branches

```java
.parallel("research", (before, branches) -> merge(before, branches.get("web"), branches.get("docs")),
        "web", "docs")
.edge("web", Graph.END)       // ends the web branch
.edge("docs", "summarise")
.edge("summarise", Graph.END) // ends the docs branch
.edge("research", "write")    // where the graph goes after the join
```

Each branch starts with the same state and follows its own edges until it reaches `Graph.END`, which ends that branch rather than the graph. The join receives the state from before the branches and each branch's final state, keyed by its first node, in the order you listed them. Then the graph follows the parallel node's own edge or route.

If a branch fails, the others still finish before the run fails, so the journal has their results.

## Approval and pausing

`requireApproval("publish")` pauses the run before each visit to `publish`. An agent node whose agent requires approval for a tool pauses in the same way. If other branches are running, they finish or pause first.

```java
RunResult<Review> result = graph.run(input);
if (result instanceof RunResult.AwaitingDecision<Review> waiting) {
    // Later, from any process that uses the same store:
    graph.resume(waiting.run(), List.of(waiting.pending().getFirst().approve("ann")));
}
```

For a step, `PendingDecision.toolName()` is the node name and `argumentsJson()` is the state it would receive. For an agent, it is the agent's own tool call. You can:

| Decision | Effect on a step |
|---|---|
| `approve` | The step runs |
| `replaceArguments` | The step runs with this state instead. It must be valid JSON for the state record. |
| `reject` | The step is skipped. The graph follows its edge or route with the state the step would have received. |

Decisions about an agent's tool calls work as they do for the agent alone.

## Crashes

`resume(runId)` continues a run that stopped because its process ended. The graph visits the nodes again in the same order, but uses the recorded state and route of every step that finished, so they don't run again. Then:

| What was running | On resume |
|---|---|
| A `READ_ONLY` or `IDEMPOTENT` step | Runs again, with the same idempotency key |
| A `SIDE_EFFECT` step | The run waits with `OUTCOME_UNKNOWN`. Approve to run it again, or reject if it already took effect. |
| An agent | Its run continues, under the usual rules for its tools |
| A parallel node | Its branches continue in the same way |

Each step's start is saved before it runs. As with tools, LangBraid can't make an external effect happen exactly once, but it never silently repeats a `SIDE_EFFECT` step. A `SIDE_EFFECT` step that can't tell whether it took effect can throw `OutcomeUnknownException`. The run then waits with `OUTCOME_UNKNOWN` in the same way, without a crash.

The graph's fingerprint covers its nodes, edges, routes' targets, approvals and state type. Resuming after any of them changed fails with `ChangedAgentException` unless you pass `RunOptions.defaults().allowingChangedAgent()`. Route functions themselves can't be compared, so change the graph's name if you change what a route does.

## Streaming

A graph's run sends the same events as an agent's: `RunStarted` with the graph's name, `DecisionRequested`, `RunFinished`, and also:

| Event | Meaning |
|---|---|
| `StepStarted` | A node is about to run |
| `StepFinished` | A node returned a new state. `next()` is where the graph goes, or `END` |

The agents it runs stream their events into the same callback, under their own run IDs.

## Drawing

```java
String definition = graph.toMermaid();                       // before it runs
String run = graph.toMermaid(graph.runRecord(result.run())); // with a run on top
String json = graph.toJson();                                // spec/graph.schema.json
```

The run version shows how often each node ran, how its latest visit ended, and which edges were taken. `RunTimeline.render` and `RunGraph.of` work on a graph's run record too.

## Run records

A graph's run record has `run.graph` and `run.input`, and one `step` operation for each visit to a node. A step records its node, its `path`, the state it received and returned, the node it went to next, any decision, and the agent run it started. `causedBy` links each step to the ones before it, so the step after a parallel node lists the last step of each branch.

`path` identifies a visit within the run, such as `2:research/web/0:fetch`: the first node of the `web` branch of the third visit in the graph. Use it to tell loops and branches apart.

## A graph as a tool

`graph.asTool(description)` lets an agent run the graph. The tool takes the state as its input and returns the final state as JSON. If the graph pauses for approval, the calling agent's run pauses too. Its pending decisions name the graph, or the agent inside it, that asked, and resuming the caller with decisions for them resumes the graph.
