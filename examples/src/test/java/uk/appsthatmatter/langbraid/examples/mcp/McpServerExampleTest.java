// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.mcp.McpServer;

class McpServerExampleTest {

    @Test
    void aHostStartsTheAgentAndPassesOnItsUsersApproval() {
        try (McpServer server = McpServerExample.serve(
                McpServerExample.support(McpServerExample.scriptedSupport()), 0)) {
            assertEquals("Support says: Order o-7 is refunded.",
                    McpServerExample.askThrough(server, McpServerExample.scriptedHost()));
        }
    }
}
