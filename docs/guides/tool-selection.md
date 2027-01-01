# Tool selection

A model is sent the name, description and schema of every tool in every call. With many tools, such as those of several MCP servers, that fills the context and makes it harder for the model to pick the right one. A `ToolSelector` offers only some of the tools at first, and adds others when they are needed.

Without a selector nothing changes: the model is offered every tool.

## Let the model search

```java
Agent<String> agent = Agent.builder("support")
        .model(model)
        .tools(mcp.tools("tickets"))
        .tools(mcp.tools("billing"))
        .toolSelector(ToolSelector.search(), "get_ticket")
        .build();
```

The model gets `get_ticket` and a tool named `search_tools`. When it needs something else, it searches with a few words, such as "refund an invoice". The best matches, up to three, are offered from its next message on.

- The names after the selector are the tools that are always offered. Name the few that most runs need, so that they need no search.
- `ToolSelector.search(5)` finds up to five at a time. Every tool that is found takes room in each later call, so a higher number saves less.
- The search compares words with names and descriptions. It needs no index and no model call, and the same words always find the same tools. It doesn't know synonyms: a search for "money back" doesn't find `create_refund`, unless the description says so. Clear names and descriptions help, and the model can search again.
- The tool has a reserved name, so no other tool of such an agent can be called `search_tools`.

### Skills

With `ToolSelector.search()`, the model is told only the names of the agent's skills, not their descriptions. A search finds skills as well as tools, and says what each is for. So give skills names that say what they do. Without a search the model sees every description, as usual.

A skill's tools can't be searched for. They come with the skill when the model loads it.

## Choose in your application

Implement `ToolSelector` to choose by what the user asks, who the user is, or your own index:

```java
.toolSelector(selection -> selection.messages().size() == 1
        ? index.bestMatches(selection.messages().getLast().text(), 5)
        : List.of(), "get_ticket")
```

It is asked before each model call, as long as there are tools left to offer. It gets the run with its user and tenant, the messages that are about to be sent, the tools that are offered, and the others. It returns the names of those to add, or none.

What it chooses for the first call is there from the start. So choosing early is cheaper than adding tools later.

| The selector | What happens |
|---|---|
| returns no names | The model keeps the tools it has. |
| returns a tool that is offered already | Nothing is added for it. |
| returns `null`, or a name the agent doesn't have | The run fails with an `AgentException` that says so. |
| throws | The run fails with an `AgentException`, with the cause. |

If it goes wrong before the first call, there is no run yet: nothing is stored, and a conversation doesn't get a turn. To go on without more tools when your index is down, catch the problem and return none.

## Rules

- **A tool that isn't offered can't be called.** The model is told that there is no such tool. That includes calls in the same message as the search.
- **Selectable tools keep their rules.** Their effect, `requireApproval` and `toolPolicy` are the same as without a selector. Finding a tool never approves a call.
- **LangBraid's own tools are always offered:** `load_skill`, `read_result`, `search_tools`, and the tool that submits a typed answer.
- **Tools of a `ToolProvider` can be chosen too**, including those of MCP servers for each tenant.
- **Text from MCP servers is untrusted.** A server writes the names and descriptions of its tools, so it influences when they are found. The search result repeats only names, and a name counts for more than a description. Use `allow` to choose which of a server's tools the agent has at all, and ask for approval of those with effects.
- **A selector isn't a permission.** It only adds tools. Once offered, a tool stays, even if the user's rights change. Leave tools that a user must not have out of the `ToolProvider`, or check in the tool.

## How long a tool stays

A tool that was offered stays offered until the run ends, after a summary of the conversation, and in later turns. The messages can mention it, and the model shouldn't have to search for it again. A selector can add more at any point, but nothing takes a tool away.

So tools add up in a long conversation in which the model searches for many things. Start a new conversation for a new subject.

How tools are added depends on the model. If it accepts added tools, which is [off by default](providers.md), they are appended to the conversation. Otherwise a new segment starts with all of them, without the model's earlier reasoning, and the provider's cache of the earlier messages can't be used for that call.

## Crashes and changes

Each choice is saved in the journal as soon as it is made, and before the model is called. A run that resumes uses it, and doesn't ask your selector again. Only a choice that wasn't saved yet when the process ended is made again.

The agent's fingerprint covers every tool, including those that were never offered, and which of them are always offered. So if one of 200 tools changes, a run only resumes with `RunOptions.allowingChangedAgent()`. It then keeps the tools that were added or used and still exist, in their new form, and the selector is asked again. That also holds for a run or conversation that started before the agent had a selector, so a call that a person approved still runs. How a selector chooses, and how many results a search has, is not covered.

LangBraid 0.1.1 can't read a run that chose tools.

## How much it saves

These are estimated input tokens, at four characters each, for an agent whose tools have about 460 characters of name, description and schema, and whose skills have descriptions of about 150. Both agents do the same work.

| Agent | First call | Largest call |
|---|---|---|
| 10 tools | 1,187 | 1,221 |
| 200 tools and 50 skills, with a search | 503 | 991 |
| The same with three searches that find new tools | 503 | 1,737 |
| 200 tools and 50 skills, without a selector | 25,334 | |

So the large agent uses less than the one with 10 tools while it has found up to about four tools. More searches go past that, by what they find. It also depends on the size of the tools: with less than about 350 characters each, 10 tools take less than the names of 50 skills, the search and what it finds.

The run record lists each choice under `run.toolSelections`, with the call that searched for it, and the tokens that tools and skills take in every call under `request.context`.
