# Security review: v0.2.0 server and clients

Date: 2026-12-19. Scope: `langbraid-server`, the Python client in `clients/python`, and how trace context crosses process boundaries (`TraceContext`, `McpServers.callMeta`, `RunContext`). The review was done by reading the code and testing each finding. It was not an independent review, and an independent review before v0.2.0 ships is still advised.

## What the server relies on

The application supplies authentication (`Authenticator`) and access rules (`RunAccess`). The server must:

- never act for a request it can't attribute to a user
- never show one user's runs to another who may not see them
- take an approver only from authentication
- resist requests that a third party causes someone's browser or client to make
- stay up under ordinary misuse

TLS, rate limiting per client and request timeouts are left to a reverse proxy. The server guide says so.

## Findings, all fixed

| # | Finding | Severity | Fix | Test |
|---|---|---|---|---|
| 1 | **Cross-site requests.** A web page can make a browser POST `text/plain` to any address without a CORS preflight. The server parsed such a body as JSON, so a page could start or approve runs for a user whose browser reaches the server: a development server on localhost, or any server whose authenticator reads cookies. | High | POSTs must declare `Content-Type: application/json`, which browsers only send cross-site after a preflight that the server never answers. Others get 415. | `LangbraidServerTest.refusesPostsThatAreNotJson` |
| 2 | **DNS rebinding in development.** Without an authenticator, every request was the user `local`. A web page can point a name it controls at 127.0.0.1 and read the answers as its own origin. | High | Without an authenticator, requests must name the local machine in `Host` (`localhost`, `127.0.0.1` or `[::1]`). Others get 401. | `LangbraidServerTest.withoutAnAuthenticatorOnlyServesRequestsThatNameTheLocalMachine` |
| 3 | **The client sent its token on redirects.** Python's `urllib` copies `Authorization` to wherever a redirect points, including other hosts. | High | The client follows no redirects; a redirect is an error. | `test_client.test_never_follows_a_redirect_with_the_token` |
| 4 | **Tokens over plain HTTP.** Nothing stopped a client sending its token unencrypted across a network. | Medium | The client refuses a token with an `http` URL unless the host is the local machine or `allow_insecure=True` is passed. | `test_client.test_refuses_to_send_a_token_unencrypted` |
| 5 | **Memory that only grew.** The per-run lock map and the cache of runs kept an entry for every run ever touched. | Medium | 256 shared locks, chosen by run ID; the cache keeps the 10,000 most recently used runs. | Existing server tests |
| 6 | **No limit on running runs.** Any user who may start runs could start any number at once. | Medium | `maxRunningRuns`, 100 by default. Starts, decisions and resumes beyond it get 429. | `LangbraidServerTest.refusesToRunMoreThanItMay` |

## Checked and found sound

- **Authentication on every route.** Every route but `/v1/openapi.json` calls the authenticator first; a null or blank user gets 401. `Authenticator.tokens` compares tokens in constant time.
- **Access on every route.** Reading, streaming, pending decisions, records, timelines and run graphs check `canRead`; deciding, resuming and cancelling check their own rule after `canRead`. Hidden runs get 404, the same as missing ones. Targets a user may not start are neither listed nor startable. `LangbraidServerTest` covers each route for another user.
- **Approver from authentication.** Decisions are built from the pending call and the authenticated user. A `decidedBy` in the body is ignored, as the run record shows.
- **Run IDs from clients.** Only IDs in the form the server creates (UUIDs) are looked up. Clients can't reach the server's own journals under `langbraid-server/`, nor the runs of nested agents, which aren't registered with the server.
- **Idempotency keys** are hashed with the user, so keys can't collide across users, and a key reused for a different request is refused.
- **Input.** Bodies are capped at 1 MiB. Jackson's default limits bound nesting and number sizes. Graph input is checked against the state type before a run is accepted. Idempotency keys are 1 to 255 characters; event IDs are parsed strictly.
- **Output.** JSON is written by Jackson, so client text can't break out of an SSE `data:` line. Responses carry `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`. Errors carry no stack traces, and unexpected failures answer "The server failed".
- **Runs outlive connections.** A disconnect never cancels a run, and cancelling needs `canCancel`.
- **Hooks that fail.** A `RunContext` that throws is logged, and the run goes on without it.

## Risks that remain, and are documented

- **Slow clients.** The JDK's HTTP server has no per-request read timeout that can be set in code, and each open stream holds a virtual thread. Put a reverse proxy with timeouts in front of a server reachable from untrusted networks.
- **One server per store.** Two servers on one store don't know which runs the other is running. The store's journal check stops the second writer, but a client may see a 409 or 500.
- **Events in memory.** A running segment keeps its events in memory until it ends.
- **Trace context goes to MCP tools.** `TraceContext.inject` sends whatever the application's propagators write, including W3C baggage if configured. Don't put secrets in baggage.
- **Prompt content in telemetry.** `withContent()` puts prompts and tool data in spans. `telemetry/redact-two-destinations` shows how a Collector can remove them.
