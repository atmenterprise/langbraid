// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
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

/** What Gemini receives, and how its responses are read. */
class GeminiModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SSE = "text/event-stream";
    private static final String DONE = chunk("""
            {"candidates":[{"content":{"role":"model","parts":[{"text":""}]},\
            "finishReason":"STOP"}],\
            "usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3,\
            "thoughtsTokenCount":4},"modelVersion":"m-001"}""");

    @Test
    void sendsTheConversationInGeminisForm() throws Exception {
        String signed = "{\"functionCall\":{\"id\":\"call_1_0\",\"name\":\"find\","
                + "\"args\":{\"city\":\"Leeds\"}},\"thoughtSignature\":\"c2ln\"}";
        Message fromGemini = new Message(Message.Role.ASSISTANT, List.of(
                new Part.ToolCall("call_1_0", "find", "{\"city\":\"Leeds\"}",
                        new ProviderData("gemini", signed))));
        Message fromElsewhere = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("Not for Gemini", new ProviderData("anthropic", "{}")),
                new Part.Text("Checking"),
                new Part.ToolCall("toolu_1", "find", "{}", null)));
        Message results = new Message(Message.Role.TOOL, List.of(
                new Part.ToolResult("call_1_0", "find", "W-1", false),
                new Part.ToolResult("toolu_1", "find", "Not found", true)));
        ToolSpec find = new ToolSpec("find", "Find", "{\"type\":\"object\"}",
                ToolEffect.READ_ONLY);
        ChatRequest request = new ChatRequest("Be brief",
                List.of(Message.user("Hi"), fromGemini, fromElsewhere, results), List.of(find),
                "{\"type\":\"object\"}", 100);

        try (HttpCassette server = HttpCassette.always(200, SSE, DONE)) {
            model(server, GeminiModel.builder("m")
                    .thinkingLevel(GeminiModel.ThinkingLevel.HIGH)).chat(request, delta -> { });

            assertEquals(JSON.readTree("""
                    {"contents":[
                      {"role":"user","parts":[{"text":"Hi"}]},
                      {"role":"model","parts":[%s]},
                      {"role":"model","parts":[{"text":"Checking"},
                        {"functionCall":{"id":"toolu_1","name":"find","args":{}}}]},
                      {"role":"user","parts":[
                        {"functionResponse":{"id":"call_1_0","name":"find",
                                             "response":{"output":"W-1"}}},
                        {"functionResponse":{"id":"toolu_1","name":"find",
                                             "response":{"error":"Not found"}}}]}],
                     "systemInstruction":{"parts":[{"text":"Be brief"}]},
                     "tools":[{"functionDeclarations":[{"name":"find","description":"Find",
                               "parametersJsonSchema":{"type":"object"}}]}],
                     "generationConfig":{"maxOutputTokens":100,
                       "responseMimeType":"application/json",
                       "responseJsonSchema":{"type":"object"},
                       "thinkingConfig":{"includeThoughts":true,"thinkingLevel":"HIGH"}}}"""
                    .formatted(signed)), server.requests().getFirst());
        }
    }

    @Test
    void joinsStreamedTextAndKeepsSignaturesWithTheirParts() throws Exception {
        String stream = chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":"
                + "[{\"text\":\"Plan\",\"thought\":true}]}}]}")
                + chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":"
                + "[{\"text\":\"Hel\"}]}}]}")
                + chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":"
                + "[{\"text\":\"lo\"}]}}]}")
                + chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":"
                + "[{\"text\":\"\",\"thoughtSignature\":\"c2ln\"}]},\"finishReason\":\"STOP\"}],"
                + "\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":3,"
                + "\"thoughtsTokenCount\":4},\"modelVersion\":\"m-001\"}");
        try (HttpCassette server = HttpCassette.always(200, SSE, stream)) {
            List<ChatDelta> deltas = new ArrayList<>();
            ChatResponse response = model(server, GeminiModel.builder("m")).chat(hi(), deltas::add);

            assertEquals(List.of(new ChatDelta.Reasoning("Plan"), new ChatDelta.Text("Hel"),
                    new ChatDelta.Text("lo")), deltas);
            List<Part> parts = response.message().parts();
            assertEquals(2, parts.size());
            assertEquals("Plan", ((Part.Reasoning) parts.get(0)).text());
            assertEquals(JSON.readTree("{\"text\":\"Hello\",\"thoughtSignature\":\"c2ln\"}"),
                    JSON.readTree(parts.get(1).providerData().json()));
            assertEquals(StopReason.COMPLETE, response.stopReason());
            assertEquals(new Usage(5, 7), response.usage());
            assertEquals("m-001", response.model());
        }
    }

    @Test
    void namesToolCallsTheSameWayEveryTime() throws Exception {
        String calls = chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"functionCall\":{\"name\":\"a\",\"args\":{}},\"thoughtSignature\":\"c2ln\"},"
                + "{\"functionCall\":{\"name\":\"b\",\"args\":{\"x\":1}}}]},"
                + "\"finishReason\":\"STOP\"}]}");
        try (HttpCassette server = HttpCassette.always(200, SSE, calls)) {
            ChatResponse response = model(server, GeminiModel.builder("m")).chat(hi(), d -> { });

            assertEquals(StopReason.TOOL_CALLS, response.stopReason());
            List<Part.ToolCall> toolCalls = response.message().toolCalls();
            assertEquals(List.of("call_1_0", "call_1_1"),
                    toolCalls.stream().map(Part.ToolCall::id).toList());
            assertEquals("{\"x\":1}", toolCalls.get(1).argumentsJson());
            assertTrue(toolCalls.get(0).providerData().json().contains("\"id\":\"call_1_0\""));
        }
    }

    @Test
    void reportsABlockedAnswerAsARefusal() throws Exception {
        String blocked = chunk("{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}");
        try (HttpCassette server = HttpCassette.always(200, SSE, blocked)) {
            assertEquals(StopReason.REFUSED,
                    model(server, GeminiModel.builder("m")).chat(hi(), d -> { }).stopReason());
        }
    }

    @Test
    void makesOneAttemptPerCall() {
        String error = "{\"error\":{\"code\":503,\"message\":\"overloaded\","
                + "\"status\":\"UNAVAILABLE\"}}";
        try (HttpCassette server = HttpCassette.always(503, "application/json", error)) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, GeminiModel.builder("m")).chat(hi(), d -> { }));
            assertTrue(e.retryable());
            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void aStreamThatEndsEarlyCanBeRetried() {
        String partial = chunk("{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":"
                + "[{\"text\":\"Hel\"}]}}]}");
        try (HttpCassette server = HttpCassette.always(200, SSE, partial)) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server, GeminiModel.builder("m")).chat(hi(), d -> { }));
            assertTrue(e.retryable());
        }
    }

    @Test
    void canLeaveOutThoughts() {
        try (HttpCassette server = HttpCassette.always(200, SSE, DONE)) {
            try {
                model(server, GeminiModel.builder("m").thoughts(false)).chat(hi(), d -> { });
            } catch (ModelException e) {
                throw new AssertionError(e);
            }
            assertFalse(server.requests().getFirst().path("generationConfig")
                    .has("thinkingConfig"));
        }
    }

    private static ChatRequest hi() {
        return new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100);
    }

    private static String chunk(String json) {
        return "data: " + json + "\r\n\r\n";
    }

    private static GeminiModel model(HttpCassette server, GeminiModel.Builder builder) {
        return builder.client(Client.builder().apiKey("test")
                .httpOptions(HttpOptions.builder().baseUrl(server.uri().toString()).build())
                .build()).build();
    }
}
