// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.failure;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.record.Redaction;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.record.RunRecordExporter;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.Tools;

class RunRecordTest {

    record Query(String query) {}

    private final RunStore store = new InMemoryRunStore();

    @Test
    void recordsWhatCausedEachCall() {
        JsonNode operations = Spec.record(agent(), run()).get("operations");
        String first = operations.at("/0/id").asText();
        assertEquals(first, operations.at("/1/causedBy/0").asText());
        assertEquals(first, operations.at("/2/causedBy/0").asText());
        assertEquals(operations.at("/1/id"), operations.at("/3/causedBy/0"));
        assertEquals(operations.at("/2/id"), operations.at("/3/causedBy/1"));
        assertEquals("Guide", operations.at("/1/sources/0/title").asText());
    }

    @Test
    void redactsOnExportButNotInTheJournal() {
        RunId run = run();
        Redaction everything = (field, tool) -> Optional.of("private");

        String redacted = new RunRecordExporter(store).export(run, everything).toJson();

        Spec.check("run-record", redacted);
        for (String secret : List.of("alpha", "beta", "found", "Guide", "All done", "Be brief")) {
            assertFalse(redacted.contains(secret), secret);
        }
        assertTrue(new RunRecordExporter(store).export(run).toJson().contains("alpha"));
    }

    @Test
    void printsATimelineFromTheExportedFileAlone() {
        String json = agent().runRecord(run()).toJson();

        String timeline = RunTimeline.render(RunRecord.fromJson(json))
                .replaceAll("\\R", "\n")
                .replaceAll("[0-9a-f-]{36}", "ID")
                .replaceAll("[0-9.]+s", "0s");

        assertEquals("""
                Run ID by agent: completed in 0s, 20 tokens in, 10 out

                #1 +0s model test/scripted: succeeded in 0s
                    sent       1 messages
                    attempt 1  failed: scripted failure
                    stopped    tool_calls, 10 tokens in, 5 out
                    asked for  search {"query":"alpha"}
                    asked for  search {"query":"beta"}

                #2 +0s tool search: succeeded in 0s, after #1
                    arguments  {"query":"alpha"}
                    result     found alpha
                    source     Guide file:guide

                #3 +0s tool search: succeeded in 0s, after #1
                    arguments  {"query":"beta"}
                    result     found beta
                    source     Guide file:guide

                #4 +0s model test/scripted: succeeded in 0s, after #2 and #3
                    sent       3 messages
                    stopped    complete, 10 tokens in, 5 out
                    said       All done

                Answer: All done
                """, timeline);
    }

    @Test
    void canExportARunInProgress() {
        AtomicReference<String> exported = new AtomicReference<>();
        Agent<String> agent = Agent.builder("agent").store(store)
                .model(ScriptedModel.of(text("Hello")))
                .interceptModel((request, context, next) -> {
                    exported.set(
                            new RunRecordExporter(store).export(context.runId()).toJson());
                    return next.proceed(request);
                })
                .build();
        agent.call("Hi");
        JsonNode record = Spec.check("run-record", exported.get());
        assertEquals("running", record.at("/run/status").asText());
    }

    @Test
    void rejectsOtherFiles() {
        assertThrows(IllegalArgumentException.class, () -> RunRecord.fromJson("{}"));
        assertThrows(IllegalArgumentException.class, () -> RunRecord.fromJson("nope"));
    }

    private RunId run() {
        return agent().run("Hi").run();
    }

    private Agent<String> agent() {
        Tool search = Tools.of("search", "Search", Query.class, ToolEffect.READ_ONLY,
                (in, ctx) -> ToolOutput.of("found " + in.query())
                        .withSources(List.of(new ToolOutput.Source("Guide", "file:guide"))));
        return Agent.builder("agent")
                .model(ScriptedModel.of(
                        failure(true),
                        toolCalls(
                                toolCall("1", "search", "{\"query\":\"alpha\"}"),
                                toolCall("2", "search", "{\"query\":\"beta\"}")),
                        text("All done")))
                .instructions("Be brief")
                .retryPolicy(new RetryPolicy(2, Duration.ZERO))
                .tools(search)
                .store(store)
                .build();
    }
}
