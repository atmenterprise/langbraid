// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.bench;

import java.time.Duration;
import java.util.List;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** The agent that the benchmarks run. */
final class BenchAgent {

    /** A tool that returns the text the agent was created with. */
    static final String LOOKUP = "lookup";
    /** A tool that needs approval, so a run pauses when the model calls it. */
    static final String PUBLISH = "publish";

    private BenchAgent() {}

    /** @param toolCalls the tool the model calls in each of its replies before it answers */
    static Agent<String> create(RunStore store, List<String> toolCalls, String lookupResult) {
        return Agent.builder("bench")
                .model(new LoopingModel(toolCalls))
                .instructions("Look things up, then answer.")
                .tools(
                        Tools.of(LOOKUP, "Looks something up", NoInput.class,
                                ToolEffect.READ_ONLY, (input, context) -> lookupResult),
                        Tools.of(PUBLISH, "Publishes the result", NoInput.class,
                                ToolEffect.IDEMPOTENT, (input, context) -> "Published"))
                .requireApproval(PUBLISH)
                .limits(Limits.of(toolCalls.size() + 1, Duration.ofHours(1)))
                .store(store)
                .build();
    }

    /** Checks that a run did all its work, so that a benchmark never times a failure. */
    static void checkCompleted(RunResult<String> result) {
        if (!(result instanceof RunResult.Completed<String> completed)
                || !completed.output().equals(LoopingModel.ANSWER)) {
            throw new IllegalStateException("The run did not complete: " + result);
        }
    }

    record NoInput() {}
}
