// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.run.Usage;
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

    /** After a summary a conversation is shorter, but still has calls that were named before. */
    @Test
    void namesNoToolCallLikeAnEarlierOne() throws Exception {
        String call = "{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                + "\"tool_calls\":[{\"function\":{\"name\":\"a\",\"arguments\":{}}}]},"
                + "\"done\":false}\n";
        try (HttpCassette server = HttpCassette.always(200, NDJSON, call + DONE)) {
            ChatResponse response = model(server).chat(new ChatRequest("", List.of(Message.user("Hi"),
                    new Message(Message.Role.ASSISTANT,
                            List.of(new Part.ToolCall("call_3_0", "a", "{}", null))),
                    new Message(Message.Role.TOOL,
                            List.of(new Part.ToolResult("call_3_0", "a", "ok", false)))),
                    List.of(), null, 100), delta -> { });
            assertEquals("call_4_0", response.message().toolCalls().getFirst().id());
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

    @Test
    void neverReportsMoreThanTheWindowOllamaLoads() {
        assertEquals(8192, window(OllamaModel.builder("m")));
        assertEquals(4096, window(OllamaModel.builder("m").contextSize(4096)));
        assertEquals(4096,
                window(OllamaModel.builder("m").contextWindow(40_960).contextSize(4096)));
        assertEquals(2048, window(OllamaModel.builder("m").contextWindow(2048)));
        assertThrows(IllegalArgumentException.class,
                () -> OllamaModel.builder("m").contextWindow(0));
    }

    @Test
    void theContextWindowIsNotSent() throws Exception {
        try (HttpCassette server = HttpCassette.always(200, NDJSON, DONE)) {
            ChatRequest request =
                    new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100);
            ChatModel model = OllamaModel.builder("m").baseUrl(server.uri())
                    .contextWindow(2048).build();
            assertEquals(OptionalLong.empty(), model.countTokens(request));
            assertEquals(new Usage(9, 4), model.chat(request, delta -> { }).usage());
            assertEquals(1, server.requests().size());
            assertEquals(JSON.readTree("{\"num_ctx\":8192,\"num_predict\":100}"),
                    server.requests().getFirst().path("options"));
        }
    }

    @Test
    void carriesHowLongToWait() throws Exception {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Retry-After", "7");
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        server.start();
        try {
            ChatModel model = OllamaModel.builder("m").baseUrl(URI.create(
                    "http://127.0.0.1:" + server.getAddress().getPort())).build();
            ModelException e = assertThrows(ModelException.class,
                    () -> model.chat(new ChatRequest("",
                            List.of(Message.user("Hi")), List.of(), null, 100), delta -> { }));
            assertTrue(e.retryable());
            assertEquals(Duration.ofSeconds(7), e.retryAfter().orElseThrow());
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refusesToolsAddedDuringAConversation() {
        ToolSpec find = new ToolSpec("find", "Find", "{\"type\":\"object\"}",
                ToolEffect.READ_ONLY);
        ChatRequest request = new ChatRequest("", List.of(Message.user("Hi")), List.of(), null,
                100, List.of(new ToolAddition(1, List.of(find))));
        try (HttpCassette server = HttpCassette.hanging()) {
            ChatModel model = model(server);
            ModelException e = assertThrows(ModelException.class,
                    () -> model.chat(request, delta -> { }));
            assertFalse(e.retryable());
            assertTrue(e.getMessage().contains("tools added during a conversation"));
            assertEquals(List.of(), server.requests());
            assertFalse(model.info().supports(ModelInfo.Capability.TOOL_ADDITIONS));
        }
    }

    private static long window(OllamaModel.Builder builder) {
        return builder.build().info().contextWindow();
    }

    private static OllamaModel model(HttpCassette server) {
        return OllamaModel.builder("m").baseUrl(server.uri()).thinking(true).build();
    }
}
