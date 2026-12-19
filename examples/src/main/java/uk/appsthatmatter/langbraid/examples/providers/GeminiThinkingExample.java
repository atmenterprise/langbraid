// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.gemini.GeminiModel;

/**
 * Gemini's own feature: the model streams summaries of its thinking at the level you choose,
 * and its thought signatures are sent back unchanged on the next call.
 */
public final class GeminiThinkingExample {

    private GeminiThinkingExample() {}

    public static void main(String[] args) {
        GeminiModel model = GeminiModel.builder(
                        args.length > 0 ? args[0] : "gemini-3-flash-preview")
                .thinkingLevel(GeminiModel.ThinkingLevel.HIGH)
                .build();
        Agent<String> agent = Agent.builder("puzzler").model(model).build();
        agent.run(Puzzle.QUESTION, Puzzle::print);
    }
}
