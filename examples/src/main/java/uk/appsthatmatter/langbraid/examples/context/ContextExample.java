// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.context;

import java.io.IOException;
import java.nio.file.Files;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.FileContentStore;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.run.Limits;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;

/**
 * An agent that reads a log that is far larger than its context budget, as in
 * docs/guides/context.md. The log is saved in a content store, the model reads it in parts, and
 * older parts are replaced by a summary. Afterwards the run and the log are deleted together.
 */
public final class ContextExample {

    record LogRequest(String service) {}

    private ContextExample() {}

    public static void main(String[] args) throws IOException {
        ContentStore contents =
                new FileContentStore(Files.createTempDirectory("langbraid-content"));
        Agent<String> agent = operator(Models.fromArgsOr(args, LogReader.model()), contents);

        RunResult<String> result = agent.run("Why did the shop's checkout fail?");
        System.out.println(RunTimeline.render(agent.runRecord(result.run())));
        System.out.println(result instanceof RunResult.Completed<String> done
                ? done.output() : result);

        Retention retention = new Retention(agent.store()).withContent(contents);
        System.out.println("Would delete: " + retention.dryRun().deleteRun(result.run()));
        System.out.println("Deleted: " + retention.deleteRun(result.run()));
    }

    static Agent<String> operator(ChatModel model, ContentStore contents) {
        return Agent.builder("operator")
                .model(model)
                .instructions("Find the cause in the log. Read on with read_result until you have"
                        + " it. Answer in one sentence.")
                .tools(Tools.of("read_log", "Reads a service's log.", LogRequest.class,
                        ToolEffect.READ_ONLY, (request, context) -> log()))
                .contentStore(contents)
                .compactor(Compactor.summarising())
                // Each summary is a model call too.
                .limits(Limits.defaults().withMaxModelCalls(40))
                .build();
    }

    /** About 48 KB, with one error about two thirds of the way through. */
    static String log() {
        StringBuilder log = new StringBuilder();
        for (int line = 1; line <= 800; line++) {
            log.append(line == 540
                    ? "line 540 ERROR checkout failed: the payment certificate has expired\n"
                    : "line %03d INFO checkout: order handled in %d ms, nothing unusual\n"
                            .formatted(line, 20 + line % 7));
        }
        return log.toString();
    }
}
