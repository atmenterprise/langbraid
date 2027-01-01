// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** What Claude receives, and how its responses are read. */
class ClaudeModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SSE = "text/event-stream";
    private static final ToolSpec SEARCH = new ToolSpec("search", "Search",
            "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}}}",
            ToolEffect.READ_ONLY);

    @Test
    void sendsTheConfiguredRequest() throws Exception {
        try (HttpCassette server = HttpCassette.always(
                200, SSE, Sse.response("end_turn", List.of(Sse.text("Hi"))))) {
            ChatRequest request = new ChatRequest("Be brief", List.of(Message.user("Hi")),
                    List.of(SEARCH), "{\"type\":\"object\"}", 1000);

            model(server, "claude-opus-5-5").chat(request, delta -> { });

            assertEquals(JSON.readTree("""
                    {"max_tokens":1000,"messages":[{"content":[{"text":"Hi","type":"text"}],
                    "role":"user"}],"model":"claude-opus-5-5",
                    "cache_control":{"type":"ephemeral"},
                    "output_config":{"effort":"high","format":{"schema":{"type":"object"},
                    "type":"json_schema"}},
                    "system":"Be brief","thinking":{"type":"adaptive","display":"summarized"},
                    "tools":[{"input_schema":{"type":"object","properties":{"q":{"type":"string"}}},
                    "name":"search","description":"Search","eager_input_streaming":true}],
                    "fallbacks":"default","stream":true}"""), server.requests().getFirst());
        }
    }

    @Test
    void asksForFallbacksOnlyWhereTheModelSupportsThem() throws Exception {
        try (HttpCassette server = HttpCassette.always(
                200, SSE, Sse.response("end_turn", List.of(Sse.text("Hi"))))) {
            model(server, "claude-haiku-5-5").chat(request(Message.user("Hi")), delta -> { });
            assertTrue(server.requests().getFirst().path("fallbacks").isMissingNode());
        }
    }

    @Test
    void sendsItsOwnContentBackUnchanged() throws Exception {
        String first = Sse.response("tool_use", List.of(
                Sse.thinking("Look it up", "sig-1=="),
                Sse.block("{\"type\":\"redacted_thinking\",\"data\":\"secret\"}"),
                Sse.toolUse("toolu_1", "search", "{\"q\":\"x\"}")));
        try (HttpCassette server = HttpCassette.always(200, SSE, first)) {
            ClaudeModel model = model(server, "claude-opus-5-5");
            List<ChatDelta> deltas = new ArrayList<>();
            ChatResponse response = model.chat(request(Message.user("Hi")), deltas::add);

            Message results = new Message(Message.Role.TOOL,
                    List.of(new Part.ToolResult("toolu_1", "search", "found", false)));
            model.chat(request(Message.user("Hi"), response.message(), results), delta -> { });

            assertEquals(List.of(new ChatDelta.Reasoning("Look it up")), deltas);
            assertEquals(JSON.readTree("""
                    [{"type":"thinking","thinking":"Look it up","signature":"sig-1=="},
                     {"type":"redacted_thinking","data":"secret"},
                     {"type":"tool_use","id":"toolu_1","name":"search","input":{"q":"x"}}]"""),
                    server.requests().get(1).at("/messages/1/content"));
            assertEquals(JSON.readTree("""
                    [{"type":"tool_result","tool_use_id":"toolu_1","content":"found",
                      "is_error":false}]"""),
                    server.requests().get(1).at("/messages/2/content"));
        }
    }

    @Test
    void sendsOnlyNeutralContentFromOtherProviders() throws Exception {
        ProviderData other = new ProviderData("ollama", "{}");
        Message earlier = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("private", other),
                new Part.Text("Hello", other),
                new Part.Opaque(other)));
        try (HttpCassette server = HttpCassette.always(
                200, SSE, Sse.response("end_turn", List.of(Sse.text("Hi"))))) {
            model(server, "claude-opus-5-5")
                    .chat(request(Message.user("Hi"), earlier, Message.user("Again")), d -> { });
            assertEquals(JSON.readTree("[{\"type\":\"text\",\"text\":\"Hello\"}]"),
                    server.requests().getFirst().at("/messages/1/content"));
        }
    }

    @Test
    void ignoresWorkThatADeclinedModelDidBeforeAFallback() throws Exception {
        String fallback = "{\"type\":\"fallback\",\"from\":{\"model\":\"claude-opus-5-5\"},"
                + "\"to\":{\"model\":\"claude-opus-5\"}}";
        String usage = "{\"output_tokens\":20,\"iterations\":["
                + "{\"type\":\"message\",\"input_tokens\":10,\"output_tokens\":7},"
                + "{\"type\":\"fallback_message\",\"input_tokens\":12,"
                + "\"cache_read_input_tokens\":3,\"output_tokens\":20}]}";
        String stream = Sse.response("end_turn", usage, List.of(
                Sse.thinking("Declined thoughts", "sig-x"),
                Sse.text("Partial "),
                Sse.toolUse("toolu_9", "search", "{}"),
                Sse.block(fallback),
                Sse.text("Answer")));
        try (HttpCassette server = HttpCassette.always(200, SSE, stream)) {
            ClaudeModel model = model(server, "claude-opus-5-5");
            ChatResponse response = model.chat(request(Message.user("Hi")), delta -> { });

            List<Part> parts = response.message().parts();
            assertEquals(List.of("Partial ", "", "Answer"),
                    parts.stream().map(ResponseText::of).toList());
            assertInstanceOf(Part.Opaque.class, parts.get(1));
            assertEquals(List.of(), response.message().toolCalls());
            assertEquals(new Usage(25, 27, 3, 0), response.usage());

            model.chat(request(Message.user("Hi"), response.message(), Message.user("More")),
                    delta -> { });
            assertEquals(JSON.readTree(fallback),
                    server.requests().get(1).at("/messages/1/content/1"));
        }
    }

    @Test
    void reportsARefusal() throws Exception {
        try (HttpCassette server = HttpCassette.always(
                200, SSE, Sse.response("refusal", List.of()))) {
            ChatResponse response =
                    model(server, "claude-opus-5-5").chat(request(Message.user("Hi")), d -> { });
            assertEquals(StopReason.REFUSED, response.stopReason());
            assertEquals(new Usage(17, 20, 5, 2), response.usage());
        }
    }

    @Test
    void anOverloadReportedWhileStreamingCanBeRetried() {
        String stream = "event: error\ndata: {\"type\":\"error\",\"error\":"
                + "{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n";
        try (HttpCassette server = HttpCassette.always(200, SSE, stream)) {
            ModelException e = assertThrows(ModelException.class, () ->
                    model(server, "claude-opus-5-5").chat(request(Message.user("Hi")), d -> { }));
            assertTrue(e.retryable(), e.getMessage());
        }
    }

    @Test
    void aStreamThatEndsEarlyCanBeRetried() {
        String complete = Sse.response("end_turn", List.of(Sse.text("Hello")));
        String cut = complete.substring(0, complete.indexOf("event: message_delta"));
        try (HttpCassette server = HttpCassette.always(200, SSE, cut)) {
            ModelException e = assertThrows(ModelException.class, () ->
                    model(server, "claude-opus-5-5").chat(request(Message.user("Hi")), d -> { }));
            assertTrue(e.retryable(), e.getMessage());
        }
    }

    private static ChatRequest request(Message... messages) {
        return new ChatRequest("", List.of(messages), List.of(SEARCH), null, 1000);
    }

    private static ClaudeModel model(HttpCassette server, String model) {
        return ClaudeModel.builder(model).client(AnthropicOkHttpClient.builder()
                .apiKey("test").baseUrl(server.uri().toString()).build()).build();
    }

    /** The visible text of a part, or nothing. */
    private static final class ResponseText {
        static String of(Part part) {
            return part instanceof Part.Text text ? text.text() : "";
        }
    }
}
