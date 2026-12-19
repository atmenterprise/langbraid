// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.anthropic.ClaudeModel;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.event.RunEvent;

/**
 * Claude's own feature: it streams a summary of its reasoning before the answer, and how much
 * it reasons is set by effort.
 */
public final class ClaudeReasoningExample {

    private ClaudeReasoningExample() {}

    public static void main(String[] args) {
        ClaudeModel model = ClaudeModel.builder(args.length > 0 ? args[0] : "claude-opus-5-5")
                .effort(ClaudeModel.Effort.HIGH)
                .reasoning(ClaudeModel.Reasoning.SUMMARIZED)
                .build();
        Agent<String> agent = Agent.builder("puzzler").model(model).build();

        agent.run("A bat and a ball cost 1.10 in total. The bat costs 1.00 more than the ball."
                + " How much does the ball cost? Answer in one sentence.", event -> {
                    switch (event) {
                        case RunEvent.ReasoningDelta reasoning ->
                                System.out.print("\u001B[2m" + reasoning.text() + "\u001B[0m");
                        case RunEvent.TextDelta text -> System.out.print(text.text());
                        case RunEvent.MessageCompleted done -> System.out.println();
                        default -> { }
                    }
                });
    }
}
