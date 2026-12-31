// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

class ChatRequestTest {

    @Test
    void acceptsToolsAddedAfterItsMessagesInOrder() {
        ChatRequest request = request(new ToolAddition(1, List.of(tool("b"))),
                new ToolAddition(2, List.of(tool("c"), tool("d"))));

        assertEquals(List.of(tool("a")), request.tools());
        assertEquals(2, request.toolAdditions().size());
    }

    @Test
    void hasNoAdditionsUnlessGiven() {
        assertEquals(request(), new ChatRequest(
                "", List.of(Message.user("1"), Message.user("2")), List.of(tool("a")), null, 9));
    }

    @Test
    void refusesAdditionsThatDoNotFitTheConversation() {
        ToolAddition first = new ToolAddition(1, List.of(tool("b")));
        ToolAddition second = new ToolAddition(2, List.of(tool("c")));

        assertThrows(IllegalArgumentException.class, () -> request(second, first));
        assertThrows(IllegalArgumentException.class,
                () -> request(new ToolAddition(3, List.of(tool("b")))));
        assertThrows(IllegalArgumentException.class,
                () -> request(new ToolAddition(1, List.of(tool("a")))));
        assertThrows(IllegalArgumentException.class, () -> request(first, first));
        assertThrows(IllegalArgumentException.class, () -> new ToolAddition(0, List.of(tool("b"))));
        assertThrows(IllegalArgumentException.class, () -> new ToolAddition(1, List.of()));
    }

    private static ChatRequest request(ToolAddition... additions) {
        return new ChatRequest("", List.of(Message.user("1"), Message.user("2")),
                List.of(tool("a")), null, 9, List.of(additions));
    }

    private static ToolSpec tool(String name) {
        return new ToolSpec(name, name, "{}", ToolEffect.READ_ONLY);
    }
}
