// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.conversation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

class ConversationExampleTest {

    private final ScriptedModel model = ConversationExample.scripted();
    private final Agent<String> agent = ConversationExample.support(model);
    private final ConversationId id = ConversationId.random();
    private final RunOptions options = RunOptions.defaults()
            .withUser("user-17").withTenant("tenant-3").withConversation(id);

    @Test
    void continuesAndLeavesOutATurnThatWasGivenUp() {
        ConversationExample.say(agent, "Policy?", options);
        ConversationExample.say(agent, "Sale items?", options);
        assertEquals(3, model.requests().get(1).messages().size(),
                "the first turn and the new message");

        assertInstanceOf(RunResult.AwaitingDecision.class,
                ConversationExample.say(agent, "Refund", options));
        assertInstanceOf(RunResult.Completed.class,
                ConversationExample.say(agent, "When do you open?", options));

        assertEquals(5, model.requests().get(3).messages().size(), "without the third turn");
        assertEquals(4, new Conversations(agent.store()).read(id).orElseThrow().turns().size());
    }

    @Test
    void refusesAnotherUser() {
        ConversationExample.say(agent, "Policy?", options);

        assertThrows(ConversationAccessException.class,
                () -> agent.run("What did they ask?", options.withUser("user-18")));
    }

    @Test
    void runsToTheEnd() {
        ConversationExample.main(new String[0]);
    }
}
