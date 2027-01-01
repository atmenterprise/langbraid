// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.run.RunContext;

/**
 * What a {@link ToolSelector} chooses from, just before a model call. Names, descriptions and
 * schemas of tools from an MCP server were written by that server, so they are data and not
 * instructions.
 *
 * @param run the run, with the user and tenant that it works for
 * @param messages everything that the model is about to be sent, oldest first, with earlier turns
 *     of the conversation
 * @param offered the tools that the model has
 * @param available the other tools, which can be chosen, in the order in which the agent has them
 */
public record ToolSelection(RunContext run, List<Message> messages, List<ToolSpec> offered,
        List<ToolSpec> available) {

    public ToolSelection {
        messages = List.copyOf(messages);
        offered = List.copyOf(offered);
        available = List.copyOf(available);
    }
}
