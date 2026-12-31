// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.Price;
import uk.appsthatmatter.langbraid.core.model.Prices;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.core.tool.Tools;

/** The context window, cached usage, retry-after and token counts. */
class OpenAiMetadataTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "sk-very-secret";
    private static final ToolSpec SEARCH = new ToolSpec("search", "Search",
            "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}}}",
            ToolEffect.READ_ONLY);

    @Test
    void theContextWindowIsUnknownUnlessSet() {
        assertNull(model("http://localhost").info().contextWindow());
        assertEquals(200_000L, builder("http://localhost").contextWindow(200_000).build()
                .info().contextWindow());
        assertThrows(IllegalArgumentException.class,
                () -> builder("http://localhost").contextWindow(0));
    }

    @Test
    void passesOnRetryAfterWithoutRetrying() throws Exception {
        String error = "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\","
                + "\"message\":\"Slow down\"}}";
        try (LocalServer server = LocalServer.json(429, Map.of("Retry-After", "20"), error)) {
            OpenAiModel model = model(server.uri());

            ModelException chat = assertThrows(ModelException.class,
                    () -> model.chat(hi(), delta -> { }));
            ModelException count = assertThrows(ModelException.class,
                    () -> model.countTokens(hi()));

            for (ModelException e : List.of(chat, count)) {
                assertTrue(e.retryable());
                assertEquals(Duration.ofSeconds(20), e.retryAfter().orElseThrow());
            }
            assertEquals(2, server.received().size());
        }
        try (LocalServer server = LocalServer.json(400, Map.of("Retry-After", "soon"), error)) {
            ModelException e = assertThrows(ModelException.class,
                    () -> model(server.uri()).chat(hi(), delta -> { }));
            assertFalse(e.retryable());
            assertTrue(e.retryAfter().isEmpty());
        }
    }

    @Test
    void aFailedCountSaysWhetherToRetryAndHidesTheKey() throws Exception {
        String unauthorised = "{\"error\":{\"type\":\"authentication_error\","
                + "\"message\":\"invalid key\"}}";
        try (LocalServer server = LocalServer.json(401, Map.of(), unauthorised)) {
            assertHidesTheKey(false, model(server.uri()));
        }
        try (LocalServer server = LocalServer.json(200, Map.of(), "{}")) {
            assertHidesTheKey(false, model(server.uri()));
        }
        LocalServer stopped = LocalServer.json(200, Map.of(), "{}");
        stopped.close();
        assertHidesTheKey(true, model(stopped.uri()));
    }

    private static void assertHidesTheKey(boolean retryable, OpenAiModel model) {
        ModelException e = assertThrows(ModelException.class, () -> model.countTokens(hi()));
        assertEquals(retryable, e.retryable(), e.getMessage());
        StringWriter trace = new StringWriter();
        e.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains(KEY), trace.toString());
    }

    @Test
    void aKeyThatCannotBeSentIsNotShown() {
        OpenAiModel model = OpenAiModel.builder("m").client(OpenAIOkHttpClient.builder()
                .apiKey(KEY + "\n").baseUrl("http://localhost/v1").build()).build();
        assertHidesTheKey(false, model);
    }

    @Test
    void anInterruptedCountEndsItsRequest() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket connection = server.accept()) {
                    InputStream in = connection.getInputStream();
                    in.read();
                    arrived.countDown();
                    in.transferTo(OutputStream.nullOutputStream());
                } catch (IOException e) {
                    // A reset connection has ended too.
                }
                ended.countDown();
            });
            OpenAiModel model = model("http://127.0.0.1:" + server.getLocalPort());
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                Thread caller = Thread.currentThread();
                Thread.ofVirtual().start(() -> {
                    try {
                        arrived.await();
                    } catch (InterruptedException e) {
                        return;
                    }
                    caller.interrupt();
                });
                ModelException e = assertThrows(ModelException.class,
                        () -> model.countTokens(hi()));
                assertFalse(e.retryable());
                assertTrue(Thread.interrupted(), "The model must keep the thread interrupted");
                assertTrue(ended.await(5, TimeUnit.SECONDS), "The request must end");
            });
        }
    }

    @Test
    void refusesToolsAddedDuringTheConversation() throws Exception {
        ChatRequest request = new ChatRequest("", List.of(Message.user("Hi")), List.of(), null,
                100, List.of(new ToolAddition(1, List.of(SEARCH))));
        try (LocalServer server = LocalServer.json(200, Map.of(), "{}")) {
            OpenAiModel model = model(server.uri());
            assertFalse(model.info().supports(ModelInfo.Capability.TOOL_ADDITIONS));
            for (ModelException e : List.of(
                    assertThrows(ModelException.class, () -> model.chat(request, delta -> { })),
                    assertThrows(ModelException.class, () -> model.countTokens(request)))) {
                assertFalse(e.retryable());
                assertTrue(e.getMessage().contains("tools added during a conversation"),
                        e.getMessage());
            }
            assertEquals(List.of(), server.received());
        }
    }

    @Test
    void readsCachedTokensAsPartOfTheInput() throws Exception {
        String usage = """
                {"input_tokens":1000,"input_tokens_details":{"cached_tokens":600,\
                "cache_write_tokens":300},"output_tokens":20,"total_tokens":1020}""";
        try (LocalServer server = LocalServer.streams(completed("[]", usage))) {
            ChatResponse response = model(server.uri()).chat(hi(), delta -> { });
            assertEquals(new Usage(1000, 20, 600, 300), response.usage());
        }
    }

    private static String completed(String output, String usage) {
        return "event: response.completed\ndata: {\"type\":\"response.completed\","
                + "\"response\":{\"id\":\"resp_1\",\"status\":\"completed\","
                + "\"model\":\"m-2026\",\"output\":" + output + ",\"usage\":" + usage + "}}\n\n";
    }

    record Query(String q) {}

    @Test
    void theRecordedCostMatchesCachedUsage() throws Exception {
        Prices prices = Prices.builder("USD")
                .price("openai", "m", Price.perMillionTokens("4", "20")
                        .withCacheReads("0.4").withCacheWrites("5"))
                .build();
        Tool search = Tools.of("search", "Search", Query.class, ToolEffect.READ_ONLY,
                (query, context) -> "found");
        String writes = completed("""
                [{"type":"function_call","id":"fc_1","call_id":"call_1","name":"search",\
                "arguments":"{\\"q\\":\\"x\\"}"}]""", """
                {"input_tokens":1000,"input_tokens_details":{"cached_tokens":0,\
                "cache_write_tokens":900},"output_tokens":20}""");
        String reads = completed("""
                [{"type":"message","id":"msg_1","role":"assistant",\
                "content":[{"type":"output_text","text":"Done"}]}]""", """
                {"input_tokens":1150,"input_tokens_details":{"cached_tokens":900,\
                "cache_write_tokens":200},"output_tokens":10}""");
        try (LocalServer server = LocalServer.streams(writes, reads)) {
            Agent<String> agent = Agent.builder("a").model(model(server.uri()))
                    .tools(search).prices(prices).build();

            RunResult<String> result = agent.run("Hi");

            assertEquals(new Usage(2150, 30, 900, 1100), result.usage());
            JsonNode record = JSON.reader()
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(agent.runRecord(result.run()).toJson());
            // 100 at 4, 900 written at 5 and 20 out at 20, per million.
            assertCost("0.0053", record.at("/operations/0/cost/amount"));
            // 50 at 4, 900 read at 0.4, 200 written at 5 and 10 out at 20, per million.
            assertCost("0.00176", record.at("/operations/2/cost/amount"));
            assertCost("0.00706", record.at("/run/cost/amount"));
        }
    }

    private static void assertCost(String expected, JsonNode amount) {
        assertEquals(0, new BigDecimal(expected).compareTo(amount.decimalValue()),
                () -> expected + " but was " + amount);
    }

    @Test
    void countsWhatChatWouldSend() throws Exception {
        String reasoning = "{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],"
                + "\"encrypted_content\":\"secret\"}";
        Message earlier = new Message(Message.Role.ASSISTANT, List.of(
                new Part.Reasoning("", new ProviderData("openai", reasoning)),
                new Part.Text("Checking"),
                new Part.ToolCall("call_1", "search", "{\"q\":\"x\"}", null)));
        Message found = new Message(Message.Role.TOOL,
                List.of(new Part.ToolResult("call_1", "search", "found", false)));
        ChatRequest request = new ChatRequest("Be brief",
                List.of(Message.user("Hi"), earlier, found), List.of(SEARCH),
                "{\"type\":\"object\",\"properties\":{}}", 100);
        String counted = "{\"object\":\"response.input_tokens\",\"input_tokens\":321}";
        try (LocalServer server = LocalServer.json(200, Map.of(), counted)) {
            OpenAiModel model = builder(server.uri()).effort(OpenAiModel.Effort.LOW)
                    .temperature(1).build();
            assertEquals(OptionalLong.of(321), model.countTokens(request));
            assertThrows(ModelException.class, () -> model.chat(request, delta -> { }));

            LocalServer.Received count = server.received().get(0);
            LocalServer.Received chat = server.received().get(1);
            assertEquals("/v1/responses/input_tokens", count.path());
            ObjectNode expected = chat.body().deepCopy();
            expected.remove(List.of(
                    "store", "max_output_tokens", "temperature", "include", "stream"));
            assertEquals(expected, count.body());
            assertEquals(JSON.readTree(reasoning), count.body().at("/input/1"));
            assertEquals("Be brief", count.body().path("instructions").asText());
            assertEquals("search", count.body().at("/tools/0/name").asText());
            assertTrue(count.body().at("/text/format/schema").isObject());
        }
    }

    private static ChatRequest hi() {
        return new ChatRequest("", List.of(Message.user("Hi")), List.of(), null, 100);
    }

    private static OpenAiModel model(String uri) {
        return builder(uri).build();
    }

    private static OpenAiModel.Builder builder(String uri) {
        return OpenAiModel.builder("m").client(OpenAIOkHttpClient.builder()
                .apiKey(KEY).baseUrl(uri + "/v1").build());
    }
}
