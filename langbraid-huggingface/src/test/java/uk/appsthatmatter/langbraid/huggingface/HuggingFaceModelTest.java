// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** What the router receives, and how its responses are read. */
class HuggingFaceModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SSE = "text/event-stream";
    private static final String DONE = "data: {\"model\":\"m\",\"choices\":[{\"index\":0,"
            + "\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":4}}\n\n"
            + "data: [DONE]\n\n";

    @Test
    void sendsTheConversationInChatCompletionsForm() throws Exception {
        Message assistant = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("Think", new ProviderData("anthropic", "{}")),
                new Part.Text("Checking"),
                new Part.ToolCall("call_1", "find", "{\"city\":\"Leeds\"}", null)));
        Message results = new Message(Message.Role.TOOL,
                List.of(new Part.ToolResult("call_1", "find", "W-1", false)));
        ToolSpec find = new ToolSpec("find", "Find", "{\"type\":\"object\"}",
                ToolEffect.READ_ONLY);
        ChatRequest request = new ChatRequest("Be brief",
                List.of(Message.user("Hi"), assistant, results), List.of(find),
                "{\"type\":\"object\"}", 100);

        try (HttpCassette server = HttpCassette.always(200, SSE, DONE)) {
            model(server, HuggingFaceModel.builder("org/m").provider("fastest").seed(1))
                    .chat(request, delta -> { });

            assertEquals(JSON.readTree("""
                    {"model":"org/m:fastest","stream":true,"max_tokens":100,
                     "stream_options":{"include_usage":true},"seed":1,
                     "response_format":{"type":"json_schema","json_schema":{"name":"output",
                       "strict":false,"schema":{"type":"object"}}},
                     "messages":[
                      {"role":"system","content":"Be brief"},
                      {"role":"user","content":"Hi"},
                      {"role":"assistant","content":"Checking",
                       "tool_calls":[{"id":"call_1","type":"function","function":{
                         "name":"find","arguments":"{\\"city\\":\\"Leeds\\"}"}}]},
                      {"role":"tool","tool_call_id":"call_1","content":"W-1"}],
                     "tools":[{"type":"function","function":{"name":"find",
                               "description":"Find","parameters":{"type":"object"}}}]}"""),
                    server.requests().getFirst());
        }
    }

    @Test
    void joinsToolCallArgumentsAndNamesCallsWithoutIds() throws Exception {
        String calls = "data: {\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":0,\"function\":{\"name\":\"a\",\"arguments\":\"{\\\"x\\\"\"}},"
                + "{\"index\":1,\"function\":{\"name\":\"b\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":0,\"function\":{\"arguments\":\":1}\"}}]},"
                + "\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        try (HttpCassette server = HttpCassette.always(200, SSE, calls)) {
            ChatResponse response = model(server, HuggingFaceModel.builder("m"))
                    .chat(hi(), delta -> { });

            assertEquals(StopReason.TOOL_CALLS, response.stopReason());
            List<Part.ToolCall> toolCalls = response.message().toolCalls();
            assertEquals(List.of("call_1_0", "call_1_1"),
                    toolCalls.stream().map(Part.ToolCall::id).toList());
            assertEquals("{\"x\":1}", toolCalls.get(0).argumentsJson());
            assertEquals("{}", toolCalls.get(1).argumentsJson());
        }
    }

    @Test
    void reportsWhatTheModelCanDo() {
        ModelInfo info = HuggingFaceModel.builder("m").token("t").tools(false)
                .structuredOutput(false).build().info();
        assertEquals(Set.of(), info.capabilities());
        assertEquals("huggingface", info.provider());
    }

    @Test
    void rejectsAProviderThatIsNotOne() {
        assertThrows(IllegalArgumentException.class,
                () -> HuggingFaceModel.builder("m").provider("a:b"));
        assertThrows(IllegalArgumentException.class,
                () -> HuggingFaceModel.builder("m").provider(" "));
    }

    @Test
    void aRejectedTokenCannotBeRetried() {
        try (HttpCassette server = HttpCassette.always(401, "application/json",
                "{\"error\":\"Invalid credentials in Authorization header\"}")) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, HuggingFaceModel.builder("m")).chat(hi(), d -> { }));
            assertFalse(e.retryable());
            assertEquals("Hugging Face returned 401: Invalid credentials in Authorization header",
                    e.getMessage());
        }
    }

    @Test
    void anErrorInTheStreamFailsTheCall() {
        try (HttpCassette server = HttpCassette.always(200, SSE,
                "data: {\"error\":{\"message\":\"Model is overloaded\"}}\n\n")) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, HuggingFaceModel.builder("m")).chat(hi(), d -> { }));
            assertEquals("Hugging Face: Model is overloaded", e.getMessage());
        }
    }

    @Test
    void aStreamThatEndsEarlyCanBeRetried() {
        try (HttpCassette server = HttpCassette.always(200, SSE,
                "data: {\"choices\":[{\"delta\":{\"content\":\"Part\"}}]}\n\n")) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, HuggingFaceModel.builder("m")).chat(hi(), d -> { }));
            assertTrue(e.retryable());
        }
    }

    private static ChatRequest hi() {
        return new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100);
    }

    private static HuggingFaceModel model(HttpCassette server, HuggingFaceModel.Builder builder) {
        return builder.baseUrl(server.uri().resolve("/v1")).token("test").build();
    }
}
