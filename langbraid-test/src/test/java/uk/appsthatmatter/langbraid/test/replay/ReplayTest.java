// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.RetryPolicy;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

class ReplayTest {

    record Query(String query) {}

    @Test
    void aRecordedRunReplaysOfflineWithTheSameTimeline(@TempDir Path dir)
            throws IOException {
        Path file = dir.resolve("run.json");
        RecordingModel recording = new RecordingModel(ScriptedModel.of(
                ScriptedReply.failure(true, "Par"),
                ScriptedReply.toolCalls(
                        ScriptedReply.toolCall("1", "search", "{\"query\":\"a\"}"),
                        ScriptedReply.toolCall("2", "search", "{\"query\":\"b\"}")),
                ScriptedReply.text("Done")));
        String recorded = timeline(recording);
        recording.save(file);

        ReplayModel replay = ReplayModel.from(file);
        List<String> streamed = new ArrayList<>();
        Agent<String> agent = agent(replay);
        RunResult<String> result =
                agent.run("Hi", event -> streamed.add(event.getClass().getSimpleName()));

        assertEquals(recorded, normalise(RunTimeline.render(agent.runRecord(result.run()))));
        assertTrue(replay.isFinished());
        assertTrue(streamed.contains("AttemptDiscarded"));
    }

    @Test
    void noticesAChangedAgent(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("run.json");
        RecordingModel recording = new RecordingModel(ScriptedModel.of(ScriptedReply.text("Hi")));
        Agent.builder("agent").model(recording).instructions("Old").build().call("Hi");
        recording.save(file);

        Agent<String> changed = Agent.builder("agent").model(ReplayModel.from(file))
                .instructions("New").build();

        assertThrows(AgentException.class, () -> changed.call("Hi"));
    }

    @Test
    void keepsTokenCountsAndTheContextWindow(@TempDir Path dir) throws Exception {
        ChatRequest request =
                new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 9);
        ChatModel counting = new ChatModel() {
            @Override
            public ModelInfo info() {
                return new ModelInfo("test", "counting", Set.of()).withContextWindow(1000);
            }

            @Override
            public ChatResponse chat(ChatRequest sent, Consumer<ChatDelta> onDelta) {
                throw new UnsupportedOperationException();
            }

            @Override
            public OptionalLong countTokens(ChatRequest counted) {
                return OptionalLong.of(7);
            }
        };
        Path file = dir.resolve("run.json");
        RecordingModel recording = new RecordingModel(counting);
        assertEquals(OptionalLong.of(7), recording.countTokens(request));
        recording.save(file);

        ReplayModel replay = ReplayModel.from(file);

        assertEquals(counting.info(), replay.info());
        assertEquals(OptionalLong.of(7), replay.countTokens(request));
        assertEquals(OptionalLong.empty(), replay.countTokens(
                new ChatRequest("Other", List.of(), List.of(), null, 9)));
    }

    @Test
    void readsRecordingsFromBefore012(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("run.json"), """
                {"model":{"provider":"p","model":"m","capabilities":["TOOLS"]},"calls":[
                {"request":{"instructions":"","messages":[],"tools":[],"outputSchemaJson":null,
                "maxOutputTokens":9},"deltas":[],"response":{"message":{"role":"ASSISTANT",
                "parts":[{"type":"text","text":"Hi","providerData":null}]},
                "stopReason":"COMPLETE","usage":{"inputTokens":1,"outputTokens":2},
                "model":"m"},"failure":null}]}""");
        ChatRequest request = new ChatRequest("", List.of(), List.of(), null, 9);

        ReplayModel replay = ReplayModel.from(file);

        assertNull(replay.info().contextWindow());
        assertEquals(OptionalLong.empty(), replay.countTokens(request));
        assertEquals(new Usage(1, 2), replay.chat(request, delta -> { }).usage());
    }

    private static String timeline(ChatModel model) {
        Agent<String> agent = agent(model);
        RunId run = agent.run("Hi").run();
        return normalise(RunTimeline.render(agent.runRecord(run)));
    }

    private static Agent<String> agent(ChatModel model) {
        Tool search = Tools.of("search", "Search", Query.class, ToolEffect.READ_ONLY,
                (in, ctx) -> "found " + in.query());
        return Agent.builder("agent").model(model).tools(search)
                .retryPolicy(new RetryPolicy(2, Duration.ZERO)).build();
    }

    private static String normalise(String timeline) {
        return timeline.replaceAll("[0-9a-f-]{36}", "ID").replaceAll("[0-9.]+s", "0s");
    }
}
