// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.huggingface.HuggingFaceModel;

/**
 * Hugging Face's own feature: the same open model can be served by several inference
 * providers, and you choose one, or a policy such as {@code fastest} or {@code cheapest}. The
 * timeline shows the model that was asked for and the one that answered.
 */
public final class HuggingFaceProviderExample {

    private HuggingFaceProviderExample() {}

    public static void main(String[] args) {
        String provider = args.length > 0 ? args[0] : "fastest";
        HuggingFaceModel model = HuggingFaceModel.builder("openai/gpt-oss-120b")
                .provider(provider)
                .build();
        Agent<String> agent = Agent.builder("puzzler").model(model).build();
        RunResult<String> result = agent.run(Puzzle.QUESTION, Puzzle::print);
        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
    }
}
