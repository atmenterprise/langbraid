// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.providers;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.schema.Description;
import uk.appsthatmatter.langbraid.examples.support.Models;

/**
 * Ollama's own feature: its {@code format} field makes a local model's answer follow a JSON
 * Schema, so typed output needs no extra tool call.
 */
public final class OllamaStructuredOutputExample {

    record Airport(
            @Description("The airport's IATA code") String code,
            String city,
            int runways) {}

    private OllamaStructuredOutputExample() {}

    public static void main(String[] args) {
        Agent<Airport> agent = Agent.builder("airports")
                .model(Models.ollama(args.length > 0 ? args[0] : "qwen3:1.7b"))
                .instructions("Answer from general knowledge.")
                .output(Airport.class)
                .build();

        RunResult<Airport> result = agent.run("Describe Leeds Bradford Airport.");

        if (result instanceof RunResult.Completed<Airport> done) {
            System.out.println(done.output());
        }
        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
    }
}
