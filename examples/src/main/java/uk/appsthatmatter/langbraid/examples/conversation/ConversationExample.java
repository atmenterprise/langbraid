// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.conversation;

import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.conversation.Conversation;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationTurn;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/**
 * A conversation over several runs, as in docs/guides/conversations.md: a follow-up question, a
 * turn that waits for approval and is given up, a user who has no access, and deletion.
 */
public final class ConversationExample {

    record Refund(String order) {}

    private ConversationExample() {}

    public static void main(String[] args) {
        Agent<String> agent = support(Models.fromArgsOr(args, scripted()));
        ConversationId id = ConversationId.random();
        RunOptions options = RunOptions.defaults()
                .withUser("user-17")
                .withTenant("tenant-3")
                .withConversation(id);

        say(agent, "What is your refund policy?", options);
        say(agent, "And for sale items?", options);
        say(agent, "Please refund order o-7.", options);
        RunResult<String> last = say(agent, "Forget the refund. When do you open?", options);

        try {
            agent.run("What did they ask?", options.withUser("user-18"));
        } catch (ConversationAccessException e) {
            System.out.println("user-18 is refused");
        }

        Conversations conversations = new Conversations(agent.store());
        Conversation conversation = conversations.read(id).orElseThrow();
        for (ConversationTurn turn : conversation.turns()) {
            System.out.printf("%s  %s  %s%n", turn.at(), turn.agentName(), turn.run());
        }
        if (last instanceof RunResult.AwaitingDecision<String> waiting) {
            giveUp(agent, waiting.run()); // A real model may ask for the refund again.
        }
        conversations.delete(id);
        System.out.println("Deleted: " + conversations.read(id).isEmpty());
    }

    /** Takes a turn. If the one before it still waits for a person, that turn is given up. */
    static RunResult<String> say(Agent<String> agent, String message, RunOptions options) {
        System.out.println("> " + message);
        RunResult<String> result;
        try {
            result = agent.run(message, options);
        } catch (ConversationBusyException busy) {
            if (!busy.isPaused()) {
                throw busy; // It may still be running in another process.
            }
            giveUp(agent, busy.run());
            System.out.println("[gave up run " + busy.run() + "]");
            result = agent.run(message, options);
        }
        switch (result) {
            case RunResult.Completed<String> done -> System.out.println(done.output());
            case RunResult.AwaitingDecision<String> waiting -> System.out.println(
                    "[waits for approval of " + waiting.pending().getFirst().toolName() + "]");
            default -> System.out.println(result);
        }
        return result;
    }

    /** Ends the turn that holds the conversation up, without what it was waiting for. */
    static void giveUp(Agent<String> agent, RunId run) {
        Cancellation cancelled = new Cancellation();
        cancelled.cancel();
        agent.resume(run, List.of(), RunOptions.defaults().withCancellation(cancelled));
    }

    static Agent<String> support(ChatModel model) {
        return Agent.builder("support")
                .model(model)
                .instructions("You answer for a shop. Refunds: 30 days, or 14 for sale items."
                        + " It opens at 9. Answer in one sentence.")
                .tools(Tools.of("refund", "Refunds an order.", Refund.class,
                        ToolEffect.SIDE_EFFECT, (refund, context) -> "Refunded " + refund.order()
                                + " for " + context.user()))
                .requireApproval("refund")
                .build();
    }

    static ScriptedModel scripted() {
        return ScriptedModel.of(
                ScriptedReply.text("You can return an order within 30 days."),
                ScriptedReply.text("Sale items can be returned within 14 days."),
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("1", "refund", "{\"order\":\"o-7\"}")),
                ScriptedReply.text("We open at 9."));
    }
}
