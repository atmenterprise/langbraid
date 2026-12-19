// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.streaming;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;

/**
 * An agent with two tools, where the second needs an ID that only the first returns. Its answer
 * is streamed as it is written. The same code runs on any model.
 */
public final class StreamingExample {

    record City(String city) {}

    record Stock(String warehouseId, String product) {}

    private StreamingExample() {}

    public static void main(String[] args) {
        Tool findWarehouse = Tools.of("find_warehouse", "Find the ID of the warehouse in a city.",
                City.class, ToolEffect.READ_ONLY,
                (in, ctx) -> in.city().equalsIgnoreCase("Leeds") ? "W-7431" : "No warehouse there");
        Tool countStock = Tools.of("count_stock",
                "Count the units of a product in a warehouse. Needs an ID from find_warehouse.",
                Stock.class, ToolEffect.READ_ONLY,
                (in, ctx) -> in.warehouseId().equals("W-7431")
                        ? "58 units"
                        : "Unknown warehouse ID. Get the ID from find_warehouse, then try again.");
        Agent<String> agent = Agent.builder("stock-checker")
                .model(Models.fromArgs(args))
                .instructions("Use the tools to find the answer. Never guess."
                        + " Reply with one short sentence.")
                .tools(findWarehouse, countStock)
                .build();

        RunResult<String> result = agent.run(
                "How many blue lamps are in stock at the Leeds warehouse?", StreamingExample::show);

        System.out.println();
        System.out.println();
        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
    }

    private static void show(RunEvent event) {
        switch (event) {
            case RunEvent.TextDelta text -> System.out.print(text.text());
            case RunEvent.AttemptDiscarded discarded ->
                    System.out.println(" [discarded, trying again]");
            case RunEvent.ToolStarted tool -> System.out.println("> " + tool.toolName());
            default -> { }
        }
    }
}
