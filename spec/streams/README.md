# Event streams

Examples of what `GET /v1/runs/{runId}/events` can send, for client tests. Every client must
read each `<name>.sse` and get what `<name>.expected.json` says:

- `events`: each complete event's `id` (null if it has none) and `type`, and its `data` where
  given. An event cut short by the end of the file is not one.
- `lastEventId`: the ID to reconnect with.
- `texts`: the text of each message, by `runId/operationId`. A `text` event replaces the
  deltas of its message.
- `end`: fields of the `end` event's data, or null if the stream ended without one, so the
  client reconnects.

The files end lines with `\n`. Lines that start with `:` are comments.
