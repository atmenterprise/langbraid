# Skills

A skill is a folder of instructions that an agent loads only when it needs them. The model first sees just each skill's name and description, so an agent can have many skills without sending them all with every call.

The folders have the format that other agent tools use:

```text
skills/
  refunds/
    SKILL.md
    references/policy.md
  deliveries/
    SKILL.md
```

```markdown
---
name: refunds
description: Decides whether an order can be refunded, and pays the money back. Use it for any question about a refund or a return.
---
# Refunds

1. Read `references/policy.md` before you decide.
2. If the policy allows the refund, call `issue_refund` once with the order and its price in pounds.
3. If it doesn't, say which rule is the reason. Never promise an exception.
```

```java
Skills skills = Skills.fromDirectory(directory).withTools("refunds", refund);
return Agent.builder("support")
        .model(model)
        .instructions("You answer for a shop.")
        .skills(skills)
        .requireApproval("issue_refund")
        .build();
```

This is [SkillsExample](../../examples/README.md#skills), which runs without a model provider.

## How a skill is loaded

1. The names and descriptions are added to the end of the agent's instructions. Write descriptions that say when to use the skill, because the model chooses by them. An agent with a [tool search](tool-selection.md#skills) gets only the names at first.
2. The model calls `load_skill` with a name, and gets the text of `SKILL.md` and a list of the skill's other files.
3. To read one of those, it calls `load_skill` again with the file as `resource`.

Each load is a tool call in the run record. With a small [budget](context.md), also set a content store. Long instructions are then saved like any large result, and the model can read all of them.

**Scripts are never run.** A skill's files are only text for the model. If a skill needs to do something, give it a tool.

## A skill's tools

Tools given with `withTools` can be called only after the skill was loaded. They follow the same rules as any other tool: they have an effect, and `requireApproval` and `toolPolicy` can name them. Their names must differ from the agent's other tools.

**A skill with tools costs more to load.** Most models don't accept new tools in the middle of a conversation. LangBraid then starts a new segment: the messages are sent again with the new tools, without the earlier reasoning, and the prompt cache starts again. Claude and OpenAI have [a setting](providers.md#adding-tools-during-a-run) that avoids this, which is off by default. Loading a skill without tools starts no segment.

If a [model interceptor](plugins.md#interceptors) builds a new `ChatRequest`, it must keep `toolAdditions()`. Otherwise the model doesn't get the tools.

If an agent has many tools but no instructions that belong to them, see [Tool selection](tool-selection.md) instead.

## Changing skills

A skill is part of its agent's definition: its name, description, text, files and tools. If any of them changes while a run is paused, the run resumes only with `RunOptions.defaults().allowingChangedAgent()`. So think of a changed `SKILL.md` as a new version of your application.

Skills are read once, by `Skills.fromDirectory`. Changing a file has no effect until the application loads the folder again and builds a new agent.

## Conversations and compaction

- A skill that was loaded in one turn of a [conversation](conversations.md) stays loaded in later ones, with its tools.
- After [compaction](context.md#compaction), a loaded skill keeps its tools, but its instructions may have been summarised. The model is told to load them again if it needs them.

## Rules for the files

- The name has at most 64 lower-case letters, digits and single hyphens, and must be the folder's name. The description has at most 1,024 characters.
- Only `name` and `description` are used. Other fields, such as `allowed-tools`, are ignored: **they don't restrict anything**.
- `SKILL.md` can have 256 KiB and any other file 1 MiB. A skill can have 500 files and 8 MiB of text. All of it is kept in memory.
- Symbolic links are refused, and files whose names start with a dot are ignored. Files that aren't UTF-8 text can't be read, and the model isn't told of them.

Skills are instructions, so load only folders that you trust as much as your own code. To write one in Java, use `Skill.of(name, description, instructions)` and `Skills.of(...)`.
