// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** What OpenAI receives, and how its responses are read. */
class OpenAiModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SSE = "text/event-stream";
    private static final String REASONING = """
            {"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"Think"}],\
            "encrypted_content":"secret"}""";

    @Test
    void sendsTheWholeConversationAndKeepsItsOwnItems() throws Exception {
        Message fromOpenAi = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("Think", new ProviderData("openai", REASONING)),
                new Part.ToolCall("call_1", "find", "{\"city\":\"Leeds\"}", new ProviderData(
                        "openai", "{\"type\":\"function_call\",\"id\":\"fc_1\","
                        + "\"call_id\":\"call_1\",\"name\":\"find\","
                        + "\"arguments\":\"{\\\"city\\\":\\\"Leeds\\\"}\"}"))));
        Message fromElsewhere = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("Not for OpenAI", new ProviderData("anthropic", "{}")),
                new Part.Text("Checking"),
                new Part.ToolCall("toolu_1", "find", "{}", null)));
        Message results = new Message(Message.Role.TOOL, List.of(
                new Part.ToolResult("call_1", "find", "W-1", false),
                new Part.ToolResult("toolu_1", "find", "Not found", true)));
        ToolSpec find = new ToolSpec("find", "Find", "{\"type\":\"object\"}",
                ToolEffect.READ_ONLY);
        ChatRequest request = new ChatRequest("Be brief",
                List.of(Message.user("Hi"), fromOpenAi, fromElsewhere, results), List.of(find),
                "{\"type\":\"object\"}", 100);

        try (HttpCassette server = HttpCassette.always(200, SSE, completed("[]"))) {
            model(server, OpenAiModel.builder("m").effort(OpenAiModel.Effort.HIGH))
                    .chat(request, delta -> { });

            assertEquals(JSON.readTree("""
                    {"model":"m","store":false,"max_output_tokens":100,
                     "instructions":"Be brief",
                     "reasoning":{"summary":"auto","effort":"high"},
                     "include":["reasoning.encrypted_content"],
                     "text":{"format":{"type":"json_schema","name":"output","strict":false,
                                       "schema":{"type":"object"}}},
                     "tools":[{"type":"function","name":"find","description":"Find",
                               "strict":false,"parameters":{"type":"object"}}],
                     "input":[
                      {"type":"message","role":"user",
                       "content":[{"type":"input_text","text":"Hi"}]},
                      %s,
                      {"type":"function_call","id":"fc_1","call_id":"call_1","name":"find",
                       "arguments":"{\\"city\\":\\"Leeds\\"}"},
                      {"type":"message","role":"assistant",
                       "content":[{"type":"output_text","text":"Checking"}]},
                      {"type":"function_call","call_id":"toolu_1","name":"find",
                       "arguments":"{}"},
                      {"type":"function_call_output","call_id":"call_1","output":"W-1"},
                      {"type":"function_call_output","call_id":"toolu_1",
                       "output":"Not found"}],
                     "stream":true}""".formatted(REASONING)),
                    server.requests().getFirst());
        }
    }

    @Test
    void leavesOutReasoningForModelsWithout() throws Exception {
        try (HttpCassette server = HttpCassette.always(200, SSE, completed("[]"))) {
            model(server, OpenAiModel.builder("m").reasoning(false)).chat(hi(), delta -> { });

            JsonNode sent = server.requests().getFirst();
            assertFalse(sent.has("reasoning"));
            assertFalse(sent.has("include"));
        }
    }

    @Test
    void readsReasoningTextAndToolCalls() throws Exception {
        String output = "[" + REASONING + ",{\"type\":\"message\",\"id\":\"msg_1\","
                + "\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\","
                + "\"text\":\"Hi\"}]},{\"type\":\"function_call\",\"id\":\"fc_1\","
                + "\"call_id\":\"call_1\",\"name\":\"find\",\"arguments\":\"{}\"}]";
        String stream = event("{\"type\":\"response.reasoning_summary_text.delta\","
                + "\"delta\":\"Think\"}")
                + event("{\"type\":\"response.output_text.delta\",\"delta\":\"Hi\"}")
                + completed(output);
        try (HttpCassette server = HttpCassette.always(200, SSE, stream)) {
            List<ChatDelta> deltas = new ArrayList<>();
            ChatResponse response = model(server, OpenAiModel.builder("m"))
                    .chat(hi(), deltas::add);

            assertEquals(List.of(new ChatDelta.Reasoning("Think"), new ChatDelta.Text("Hi")),
                    deltas);
            assertEquals(StopReason.TOOL_CALLS, response.stopReason());
            List<Part> parts = response.message().parts();
            assertEquals("Think", ((Part.Reasoning) parts.get(0)).text());
            assertEquals(JSON.readTree(REASONING),
                    JSON.readTree(parts.get(0).providerData().json()));
            assertEquals("Hi", response.message().text());
            assertEquals("call_1", response.message().toolCalls().getFirst().id());
            assertEquals(new uk.appsthatmatter.langbraid.core.run.Usage(5, 7), response.usage());
            assertEquals("m-2026", response.model());
        }
    }

    @Test
    void reportsARefusal() throws Exception {
        String output = "[{\"type\":\"message\",\"id\":\"msg_1\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"refusal\",\"refusal\":\"I can't help\"}]}]";
        try (HttpCassette server = HttpCassette.always(200, SSE, completed(output))) {
            ChatResponse response = model(server, OpenAiModel.builder("m"))
                    .chat(hi(), delta -> { });

            assertEquals(StopReason.REFUSED, response.stopReason());
            assertEquals("I can't help", response.message().text());
        }
    }

    @Test
    void aFailedResponseSaysWhetherToRetry() {
        String failed = event("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\","
                + "\"error\":{\"code\":\"server_error\",\"message\":\"Try again\"}}}");
        try (HttpCassette server = HttpCassette.always(200, SSE, failed)) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, OpenAiModel.builder("m")).chat(hi(), delta -> { }));
            assertTrue(e.retryable());
            assertEquals("OpenAI reported an error: Try again (server_error)", e.getMessage());
        }
    }

    @Test
    void aStreamThatEndsEarlyCanBeRetried() {
        String partial = event("{\"type\":\"response.output_text.delta\",\"delta\":\"Hi\"}");
        try (HttpCassette server = HttpCassette.always(200, SSE, partial)) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, OpenAiModel.builder("m")).chat(hi(), delta -> { }));
            assertTrue(e.retryable());
        }
    }

    @Test
    void anEffortNeedsReasoning() {
        assertThrows(IllegalStateException.class, () -> OpenAiModel.builder("m")
                .reasoning(false).effort(OpenAiModel.Effort.LOW)
                .client(OpenAIOkHttpClient.builder().apiKey("test").build()).build());
    }

    private static ChatRequest hi() {
        return new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100);
    }

    private static String completed(String output) {
        return event("{\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\","
                + "\"status\":\"completed\",\"model\":\"m-2026\",\"output\":" + output
                + ",\"usage\":{\"input_tokens\":5,\"output_tokens\":7}}}");
    }

    private static String event(String json) {
        try {
            String type = JSON.readTree(json).path("type").asText();
            return "event: " + type + "\ndata: " + json + "\n\n";
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static OpenAiModel model(HttpCassette server, OpenAiModel.Builder builder) {
        return builder.client(OpenAIOkHttpClient.builder().apiKey("test")
                .baseUrl(server.uri().resolve("/v1").toString()).build()).build();
    }
}
