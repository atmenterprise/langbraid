# LangBraid formats

Draft JSON Schemas (2020-12) from milestone M0. They become a public contract in v0.1.0, so review changes carefully.

| Schema | Describes |
|---|---|
| `run-record.schema.json` | The complete export of a run |
| `run-event.schema.json` | One streamed event |
| `run-graph.schema.json` | The calls in a run and what caused them |
| `graph.schema.json` | A graph's definition: its nodes, edges, routes and parallel branches |
| `server.openapi.json` | The HTTP API of `langbraid-server` (OpenAPI 3.1) |

Rules for readers:

- Ignore unknown fields, operation types and event types.
- A captured value is `recorded`, `redacted` or `not_recorded`. Never treat the last two as empty.
- A model call sent the instructions, the tools and the first `messageCount` messages. This works because a conversation is only ever appended to. If an attempt has `changedRequest`, it sent that instead.
- If a call's request has `firstMessage`, it sent the messages from that index up to `messageCount`, and not those before it. That happens after a new segment started, which `run.segments` lists with its reason: the conversation came close to its context budget, the run resumed with a changed agent, or tools were added for a model that only accepts them at the start of a conversation. The messages that a segment starts with are added to the conversation, and repeat what was kept.
- Tools can be added during a run, for example when the model loads a skill. A call was sent `conversation.tools`, or the `tools` of its segment if that has any, and each of `conversation.toolAdditions` whose `afterMessage` is more than the call's `firstMessage` (or 0) and at most its `messageCount`. If the run continues from an earlier turn of the same agent and model, it was also sent the tools that were added during that turn.
- `run.toolSelections` lists the tools that were chosen for an agent that offers only some of its tools at first, each time with the tool call that searched for them, or without one if the application chose. Tools that were chosen before the first call are part of `conversation.tools`, and the others were added as described above. An agent's tools that were never chosen are not in the record, although its fingerprint covers them.
- `run.skills` lists the skills that were loaded, each with a hash of its content and the tool call that loaded it.
- A model call with the `purpose` `summary` wrote the summary for a segment. Its `messageCount` is 0, and its attempts have the `changedRequest` that was sent. Its answer, without reasoning, comes after all messages that were sent, so its index can change while the run isn't finished. A summary can repeat what tools returned, so it is redacted if the results or arguments of any of those tools are.
- A run with `run.conversationId` is a turn of that conversation. Its record holds only its own messages. If it has `run.previousRunId`, the messages of that run, and of the turns it continues from in the same way, were sent first. If such a run has segments, its last segment already includes the turns before it. The call's `earlierMessageCount` says how many. Their reasoning is left out if the instructions, tools, output or model had changed since, and the steps between their input and answer if the agent has no tools.
- A model call's `request.context` says how many input tokens each section of the request took, before the call was made. The model's own count is in `usage`. A run that stopped because its next call didn't fit has the same under `run.context`.
- A tool call with `resultContent` returned more than `result` shows. The application's content store has all of it. The result of `read_result` is part of another call's result, so it is redacted if that tool's results are.
- `reasoning` is the model's own account, not verified evidence.
- A graph's run has `run.graph`, and its operations are `step`s. It keeps `run.agent` with the graph's name and fingerprint, so readers of agent runs can still read it.
- A step with `route` went to `next` because its route chose it from the step's `output`. Without `route`, `next` is the step's only edge.

Files in `examples/` start with `valid-` or `invalid-`, and the build checks each against its schema.

`tests/` reads run records with nothing but Python's standard library. [`run_record_causes.py`](tests/run_record_causes.py) explains why a run went the way it did, such as a rejected or interrupted tool, a reached limit, a model fallback or a route, and [`test_run_records.py`](tests/test_run_records.py) checks it against records that `RunRecordCasesTest` writes to `langbraid-test/target/run-records`:

```sh
mvn -pl langbraid-test -am test -Dtest=RunRecordCasesTest -Dsurefire.failIfNoSpecifiedTests=false
python3 -m unittest discover -s spec/tests -v
```

[`streams/`](streams/README.md) has examples of event streams from the server, including interrupted ones and event types a client doesn't know. Every client must read them as their `.expected.json` files say.

[`compat/v0.1.0/`](compat/v0.1.0) and [`compat/v0.1.1/`](compat/v0.1.1) hold the schemas that those releases published. The tests check the run records, run graphs and graph definitions they export, and every valid example, against them too, so that readers written for an earlier release can read what this version writes.
