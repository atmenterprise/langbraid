// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/**
 * Tests that every {@link ChatModel} must pass. Extend it in a provider's tests.
 *
 * <p>The tests replay cassettes from {@link #cassettes()}, so they run offline. To record them
 * again against the real service, run with {@code -Dlangbraid.cassettes=record}.
 */
public abstract class ChatModelContract {

    private static final String INSTRUCTIONS = "You are a test assistant. Keep answers short.";
    private static final ToolSpec WEATHER = new ToolSpec(
            "get_weather",
            "Get the current weather in a city.",
            """
            {"type":"object","properties":{"city":{"type":"string"}},\
            "required":["city"],"additionalProperties":false}""",
            ToolEffect.READ_ONLY);
    private static final String CITY_SCHEMA = """
            {"type":"object","properties":{"city":{"type":"string"},\
            "country":{"type":"string"}},"required":["city","country"],\
            "additionalProperties":false}""";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration PROMPTLY = Duration.ofSeconds(5);

    private String testName;

    /** Creates the model under test, sending its requests to this address. */
    protected abstract ChatModel model(URI baseUrl);

    /** The real service, used when recording. */
    protected abstract URI upstream();

    /** Where the cassettes are. Each test uses the file named after it. */
    protected Path cassettes() {
        return Path.of("src", "test", "resources", "cassettes");
    }

    /** Enough for a short answer after the model has reasoned about it. */
    protected int maxOutputTokens() {
        return 4096;
    }

    protected final HttpCassette.Mode mode() {
        return HttpCassette.Mode.fromSystemProperty();
    }

    @BeforeEach
    final void rememberTestName(TestInfo test) {
        testName = test.getTestMethod().orElseThrow().getName();
    }

    @Test
    void streamsTextThatMatchesTheResponse() throws ModelException {
        List<ChatDelta> deltas = new ArrayList<>();
        ChatResponse response = replay(1).chat(
                request(List.of(Message.user("Say hello in five words or fewer.")), List.of()),
                deltas::add)
                .getFirst();

        assertEquals(StopReason.COMPLETE, response.stopReason());
        assertFalse(response.message().text().isBlank());
        assertEquals(response.message().text(), joined(deltas, ChatDelta.Text.class));
        assertTrue(response.usage().inputTokens() > 0 && response.usage().outputTokens() > 0);
        assertFalse(response.model().isBlank());
    }

    @Test
    void asksForATool() throws ModelException {
        ChatResponse response = replay(1).chat(weatherRequest(List.of()), delta -> { })
                .getFirst();

        assertEquals(StopReason.TOOL_CALLS, response.stopReason());
        Part.ToolCall call = response.message().toolCalls().getFirst();
        assertEquals("get_weather", call.name());
        assertFalse(call.id().isBlank());
        assertTrue(readJson(call.argumentsJson()).path("city").asText().contains("Leeds"));
    }

    @Test
    void continuesAfterAToolResult() throws ModelException {
        ChatResponse answer = replay(2).chat(weatherRequest(List.of()), delta -> { }, first -> {
            Message call = first.message();
            List<Part> results = call.toolCalls().stream()
                    .map(c -> (Part) new Part.ToolResult(
                            c.id(), c.name(), "Sunny and 21 degrees Celsius", false))
                    .toList();
            return weatherRequest(List.of(call, new Message(Message.Role.TOOL, results)));
        }).getLast();

        assertEquals(StopReason.COMPLETE, answer.stopReason());
        assertTrue(answer.message().text().contains("21"), answer.message().text());
    }

    @Test
    void stopsAtTheOutputLimit() throws ModelException {
        ChatRequest request = new ChatRequest(INSTRUCTIONS,
                List.of(Message.user("Count from 1 to 300, separated by spaces.")),
                List.of(), null, 30);
        ChatResponse response = replay(1).chat(request, delta -> { }).getFirst();
        assertEquals(StopReason.MAX_TOKENS, response.stopReason());
    }

    @Test
    void followsAnOutputSchema() throws ModelException {
        assumeTrue(model(URI.create("http://127.0.0.1")).info()
                .supports(ModelInfo.Capability.STRUCTURED_OUTPUT));
        ChatRequest request = new ChatRequest(INSTRUCTIONS,
                List.of(Message.user("Which city and country is Leeds Bradford Airport in?")),
                List.of(), CITY_SCHEMA, maxOutputTokens());

        ChatResponse response = replay(1).chat(request, delta -> { }).getFirst();

        JsonNode answer = readJson(response.message().text());
        assertEquals("Leeds", answer.path("city").asText());
        assertEquals(Set.of("city", "country"), fieldNames(answer));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503, 529})
    void serverErrorsCanBeRetried(int status) {
        assertTrue(failure(status).retryable());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 404})
    void requestErrorsCannot(int status) {
        assertFalse(failure(status).retryable());
    }

    @Test
    void stopsWhenInterruptedBeforeTheResponse() {
        try (HttpCassette server = HttpCassette.hanging()) {
            assertStopsWhenInterrupted(server);
        }
    }

    @Test
    void stopsWhenInterruptedWhileStreaming() {
        Path text = cassettes().resolve("streamsTextThatMatchesTheResponse.json");
        try (HttpCassette server = HttpCassette.replayThenHang(text, 600)) {
            assertStopsWhenInterrupted(server);
        }
    }

    private void assertStopsWhenInterrupted(HttpCassette server) {
        ChatModel model = model(server.uri());
        ChatRequest request =
                request(List.of(Message.user("Say hello in five words or fewer.")), List.of());
        assertTimeoutPreemptively(PROMPTLY, () -> {
            Thread caller = Thread.currentThread();
            Thread.ofVirtual().start(() -> {
                sleep(Duration.ofMillis(300));
                caller.interrupt();
            });
            assertThrows(ModelException.class, () -> model.chat(request, delta -> { }));
            assertTrue(Thread.interrupted(), "The model must keep the thread interrupted");
        });
    }

    private ModelException failure(int status) {
        String body = "{\"type\":\"error\",\"error\":{\"type\":\"api_error\","
                + "\"message\":\"scripted\"}}";
        try (HttpCassette server = HttpCassette.always(status, "application/json", body)) {
            ChatRequest request = request(List.of(Message.user("Hi")), List.of());
            return assertThrows(ModelException.class,
                    () -> model(server.uri()).chat(request, delta -> { }));
        }
    }

    private ChatRequest weatherRequest(List<Message> after) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.user("What is the weather in Leeds right now?"));
        messages.addAll(after);
        return request(messages, List.of(WEATHER));
    }

    private ChatRequest request(List<Message> messages, List<ToolSpec> tools) {
        return new ChatRequest(INSTRUCTIONS, messages, tools, null, maxOutputTokens());
    }

    private Conversation replay(int calls) {
        return new Conversation(calls);
    }

    /** Sends requests through this test's cassette, checking that they match it. */
    private final class Conversation {

        private final int calls;

        private Conversation(int calls) {
            this.calls = calls;
        }

        List<ChatResponse> chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                throws ModelException {
            return chat(request, onDelta, response -> {
                throw new IllegalStateException("Only one call expected");
            });
        }

        /** Sends the request, then one made from each response, until all calls are made. */
        List<ChatResponse> chat(ChatRequest first, Consumer<ChatDelta> onDelta,
                Function<ChatResponse, ChatRequest> nextRequest) throws ModelException {
            Path file = cassettes().resolve(testName + ".json");
            List<ChatResponse> responses = new ArrayList<>();
            try (HttpCassette server = HttpCassette.open(file, mode(), upstream())) {
                ChatModel model = model(server.uri());
                ChatRequest request = first;
                try {
                    for (int i = 0; i < calls; i++) {
                        if (i > 0) {
                            request = nextRequest.apply(responses.getLast());
                        }
                        responses.add(model.chat(request, onDelta));
                    }
                } finally {
                    assertEquals(List.of(), server.problems());
                }
            }
            return responses;
        }
    }

    private static String joined(List<ChatDelta> deltas, Class<? extends ChatDelta> kind) {
        StringBuilder text = new StringBuilder();
        for (ChatDelta delta : deltas) {
            if (kind.isInstance(delta) && delta instanceof ChatDelta.Text t) {
                text.append(t.text());
            }
        }
        return text.toString();
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode readJson(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new AssertionError("Not JSON: " + json, e);
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
