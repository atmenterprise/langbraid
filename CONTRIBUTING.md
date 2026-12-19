# Contributing to LangBraid

Thank you for helping. LangBraid is in early development, so the API may still change, and issues, fixes, tests, documentation and new providers or run stores are all welcome.

## Before you start

- **Small fixes** (typos, documentation, clear bugs with a test) can go straight to a pull request.
- **Larger changes** (a new module, a change to a public API, the journal or the resume rules) should start with an issue, so we can agree the approach before you spend time on it. Check [PLAN.md](docs/design/PLAN.md) and the [release plans](docs/design/PLAN-v0.1.0.md) first: some features are deliberately left for later.
- **Security problems** should not be reported in a public issue. Contact the maintainers privately and give us time to fix them before they are disclosed.

## Setting up

You need:

- Java 21 or later (CI builds on 21 and 25)
- Maven 3.9 or later
- Docker, to run the PostgreSQL tests (they are skipped without it)

```sh
git clone https://github.com/atmenterprise/langbraid.git
cd langbraid
mvn install
```

This builds every module and runs every test. Provider tests replay recorded traffic, so you need no network access or API keys.

To work on one module, build it with the modules it depends on:

```sh
mvn -pl langbraid-openai -am verify
```

Before opening a pull request, run what CI runs:

```sh
mvn -B verify
mvn -B -P release verify -DskipTests -Dgpg.skip
```

## Rules the code follows

These come from [PLAN.md](docs/design/PLAN.md). Pull requests that break them will be asked to change.

- **`langbraid-core` stays small.** It depends only on SLF4J and Jackson. Anything that needs another library belongs in its own module.
- **No provider or JSON library types in public signatures.** JSON is passed as strings.
- **No classpath scanning or global registries.** Everything an agent uses is passed to its builder.
- **Crash safety comes first.** A change must never make a resumed run repeat a model call, or repeat a `SIDE_EFFECT` tool without asking a person. Changes to the agent loop, journal or run stores need tests that stop the run and resume it.
- **Nothing secret is written down.** API keys never appear in journals, logs, errors or recordings. Prompts and tool content stay out of logs and telemetry unless the user turns them on.
- **Tools are `SIDE_EFFECT` unless declared otherwise.**
- **New event types are allowed; removing or changing existing ones is a breaking change.** The same goes for the JSON formats in `spec/`: change the schema and its version together.

## Tests

Every change needs tests, and tests must run offline.

- Use `ScriptedModel` from `langbraid-test` for agent behaviour, instead of calling a real model.
- A new `ChatModel` must pass `ChatModelContract`, and a new `RunStore` must pass `RunStoreContract`, including its crash tests.
- Provider tests replay recorded HTTP traffic. To record again against the real service, set the provider's credentials and run, for example:

  ```sh
  mvn -pl langbraid-openai test -Dlangbraid.cassettes=record
  ```

  Recording makes a few billed calls. Headers are never saved, but read the new recordings before you commit them anyway.

## Adding a provider

1. Create a `langbraid-<provider>` module, add it to the root `pom.xml` and to `langbraid-bom`.
2. Implement `ChatModel` using the provider's official Java SDK where there is one, with the SDK's own retries turned off: LangBraid retries and records every attempt itself.
3. Run `ChatModelContract` against recorded traffic.
4. Document its options in [docs/guides/providers.md](docs/guides/providers.md), add it to the module table in the [README](README.md), and add it to the streaming example in `examples`.

## Documentation

Update the guides in `docs/guides` and the README when you change behaviour that users can see. Write plainly: short sentences, everyday words, and an example where one helps.

## Pull requests

- Keep each pull request to one change, and explain what it changes and why.
- Link the issue it closes, if there is one.
- Make sure CI passes. A pull request may also get an automated review; a maintainer still reviews and merges it.
- Commit messages start with a short summary in the imperative, such as "Add Gemini thought signatures".

## Licence

LangBraid is licensed under the [Apache License, Version 2.0](LICENSE). By contributing, you agree that your contribution is licensed under the same terms.

Start every new Java file with this header:

```java
// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter
```
