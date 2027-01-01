// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.List;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Tools that became available partway through a conversation.
 *
 * @param afterMessage how many messages came before the tools: they are available after the first
 *     {@code afterMessage} messages of the request, so 1 means after the first message
 * @param tools the added tools, without those that were already available
 */
public record ToolAddition(int afterMessage, List<ToolSpec> tools) {

    public ToolAddition {
        if (afterMessage < 1) {
            throw new IllegalArgumentException("Tools can only be added after a message");
        }
        tools = List.copyOf(tools);
        if (tools.isEmpty()) {
            throw new IllegalArgumentException("Need at least one tool to add");
        }
    }
}
