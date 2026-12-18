// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** What Ollama receives, and how its responses are read. */
class OllamaModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NDJSON = "application/x-ndjson";
    private static final String DONE = "{\"model\":\"m\",\"message\":{\"role\":\"assistant\","
            + "\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\","
            + "\"prompt_eval_count\":9,\"eval_count\":4}\n";

    @Test
    void sendsTheConversationInOllamasForm() throws Exception {
        Message assistant = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("Think", null),
                new Part.Text("Checking"),
                new Part.ToolCall("call_1_0", "find", "{\"city\":\"Leeds\"}", null)));
        Message results = new Message(Message.Role.TOOL,
                List.of(new Part.ToolResult("call_1_0", "find", "W-1", false)));
        ToolSpec find = new ToolSpec("find", "Find", "{\"type\":\"object\"}",
                ToolEffect.READ_ONLY);
        ChatRequest request = new ChatRequest("Be brief",
                List.of(Message.user("Hi"), assistant, results), List.of(find),
                "{\"type\":\"object\"}", 100);

        try (HttpCassette server = HttpCassette.always(200, NDJSON, DONE)) {
            model(server).chat(request, delta -> { });

            assertEquals(JSON.readTree("""
                    {"model":"m","stream":true,"think":true,"format":{"type":"object"},
                     "options":{"num_ctx":8192,"num_predict":100},
                     "messages":[
                      {"role":"system","content":"Be brief"},
                      {"role":"user","content":"Hi"},
                      {"role":"assistant","content":"Checking","thinking":"Think",
                       "tool_calls":[{"id":"call_1_0","function":{"name":"find",
                                      "arguments":{"city":"Leeds"}}}]},
                      {"role":"tool","tool_name":"find","tool_call_id":"call_1_0",
                       "content":"W-1"}],
                     "tools":[{"type":"function","function":{"name":"find",
                               "description":"Find","parameters":{"type":"object"}}}]}"""),
                    server.requests().getFirst());
        }
    }

    @Test
    void namesToolCallsTheSameWayEveryTime() throws Exception {
        String calls = "{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                + "\"tool_calls\":[{\"function\":{\"name\":\"a\",\"arguments\":{}}},"
                + "{\"function\":{\"name\":\"b\",\"arguments\":{}}}]},\"done\":false}\n";
        try (HttpCassette server = HttpCassette.always(200, NDJSON, calls + DONE)) {
            ChatResponse response = model(server).chat(new ChatRequest("",
                    List.of(Message.user("Hi")), List.of(), null, 100), delta -> { });

            assertEquals(StopReason.TOOL_CALLS, response.stopReason());
            assertEquals(List.of("call_1_0", "call_1_1"),
                    response.message().toolCalls().stream().map(Part.ToolCall::id).toList());
        }
    }

    @Test
    void anErrorInTheStreamFailsTheCall() {
        try (HttpCassette server = HttpCassette.always(
                200, NDJSON, "{\"error\":\"model ran out of memory\"}\n")) {
            ModelException e = assertThrows(ModelException.class, () -> model(server).chat(
                    new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100),
                    delta -> { }));
            assertEquals("Ollama: model ran out of memory", e.getMessage());
        }
    }

    @Test
    void aStreamThatEndsEarlyCanBeRetried() {
        try (HttpCassette server = HttpCassette.always(
                200, NDJSON, "{\"message\":{\"content\":\"Part\"},\"done\":false}\n")) {
            ModelException e = assertThrows(ModelException.class, () -> model(server).chat(
                    new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100),
                    delta -> { }));
            assertTrue(e.retryable());
        }
    }

    private static OllamaModel model(HttpCassette server) {
        return OllamaModel.builder("m").baseUrl(server.uri()).thinking(true).build();
    }
}
