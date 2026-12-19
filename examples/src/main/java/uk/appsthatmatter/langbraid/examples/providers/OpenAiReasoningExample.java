// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.openai.OpenAiModel;

/**
 * OpenAI's own feature: the model streams reasoning summaries at the effort you choose, and
 * its encrypted reasoning is carried to the next call without anything being stored at OpenAI.
 */
public final class OpenAiReasoningExample {

    private OpenAiReasoningExample() {}

    public static void main(String[] args) {
        OpenAiModel model = OpenAiModel.builder(args.length > 0 ? args[0] : "gpt-5.2")
                .effort(OpenAiModel.Effort.HIGH)
                .build();
        Agent<String> agent = Agent.builder("puzzler").model(model).build();
        agent.run(Puzzle.QUESTION, Puzzle::print);
    }
}
