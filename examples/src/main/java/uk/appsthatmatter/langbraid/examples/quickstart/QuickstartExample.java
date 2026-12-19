// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.quickstart;

import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;

/** The code in docs/guides/quickstart.md. Keep the two the same. */
public final class QuickstartExample {

    private QuickstartExample() {}

    /** What the model must send to the tool. */
    record City(String name) {}

    public static void main(String[] args) {
        ChatModel model = Models.fromArgs(args);

        Tool weather = Tools.of("get_weather", "Today's weather in a city.", City.class,
                ToolEffect.READ_ONLY, (city, context) -> "Sunny and 21°C in " + city.name());

        Agent<String> agent = Agent.builder("forecaster")
                .model(model)
                .instructions("Use the tools. Answer in one sentence.")
                .tools(weather)
                .build();

        RunResult<String> result = agent.run("What is the weather in Leeds?", event -> {
            switch (event) {
                case RunEvent.TextDelta text -> System.out.print(text.text());
                case RunEvent.ToolStarted tool -> System.out.println("[" + tool.toolName() + "]");
                case RunEvent.MessageCompleted done -> System.out.println();
                default -> { }
            }
        });

        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
    }
}
