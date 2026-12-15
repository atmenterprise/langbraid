# LangBraid formats

Draft JSON Schemas (2020-12) from milestone M0. They become a public contract in v0.1.0, so review changes carefully.

| Schema | Describes |
|---|---|
| `run-record.schema.json` | The complete export of a run |
| `run-event.schema.json` | One streamed event |
| `run-graph.schema.json` | The calls in a run and what caused them |

Rules for readers:

- Ignore unknown fields, operation types and event types.
- A captured value is `recorded`, `redacted` or `not_recorded`. Never treat the last two as empty.
- A model call sent the instructions, the tools and the first `messageCount` messages. This works because a conversation is only ever appended to. If an attempt has `changedRequest`, it sent that instead.
- `reasoning` is the model's own account, not verified evidence.

Files in `examples/` start with `valid-` or `invalid-`, and the build checks each against its schema.
