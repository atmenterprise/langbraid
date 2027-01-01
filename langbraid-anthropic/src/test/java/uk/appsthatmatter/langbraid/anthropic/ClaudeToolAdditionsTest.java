// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.message.ProviderData;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Tools added during a conversation. */
class ClaudeToolAdditionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";
    private static final String TOOLS_BETA = "inline-tools-2026-09-15";
    private static final String DONE = Sse.response("end_turn", List.of(Sse.text("Done")));
    private static final ToolSpec LOAD = tool("load_skill", "name");
    private static final ToolSpec SEARCH = tool("search", "q");
    private static final ToolSpec REFUND = tool("refund", "order");
    private static final ToolSpec SEND = tool("send", "to");

    private static final Message HI = Message.user("Hi");
    private static final Message LOADS = new Message(Message.Role.ASSISTANT, List.of(
            new Part.Reasoning("Look", new ProviderData("anthropic",
                    "{\"type\":\"thinking\",\"thinking\":\"Look\",\"signature\":\"s==\"}")),
            new Part.ToolCall("toolu_1", "load_skill", "{\"name\":\"x\"}", null)));
    private static final Message LOADED = new Message(Message.Role.TOOL,
            List.of(new Part.ToolResult("toolu_1", "load_skill", "loaded", false)));
    private static final Message ANSWER =
            new Message(Message.Role.ASSISTANT, List.of(new Part.Text("Hello")));

    @Test
    void declaresTheCapabilityOnlyWhenItIsOn() {
        assertFalse(model("http://localhost", false).info()
                .supports(ModelInfo.Capability.TOOL_ADDITIONS));
        ModelInfo on = model("http://localhost", true).info();
        assertTrue(on.supports(ModelInfo.Capability.TOOL_ADDITIONS));
        assertTrue(on.supports(ModelInfo.Capability.TOOLS));
        assertTrue(on.supports(ModelInfo.Capability.STRUCTURED_OUTPUT));
    }

    @Test
    void sendsToolsAfterTheResultsTheyFollow() throws Exception {
        ChatRequest request = request(List.of(HI, LOADS, LOADED, ANSWER, HI),
                new ToolAddition(3, List.of(SEARCH, REFUND)), new ToolAddition(5, List.of(SEND)));
        String calls = Sse.response("tool_use",
                List.of(Sse.toolUse("toolu_2", "refund", "{\"order\":\"1\"}")));
        try (LocalServer server = LocalServer.streams(calls)) {
            ChatResponse response =
                    model(server.uri(), true).chat(request, delta -> { });

            assertEquals("refund", response.message().toolCalls().getFirst().name());
            LocalServer.Received sent = server.received().getFirst();
            assertEquals(List.of(FALLBACK_BETA + "," + TOOLS_BETA),
                    sent.headers().get("anthropic-beta"));
            assertEquals(JSON.readTree("""
                    {"max_tokens":100,"model":"claude-opus-5-5","stream":true,
                     "cache_control":{"type":"ephemeral"},"fallbacks":"default",
                     "output_config":{"effort":"high","format":{"type":"json_schema",
                      "schema":{"type":"object"}}},
                     "system":"Be brief","thinking":{"type":"adaptive","display":"summarized"},
                     "tools":[%s],
                     "messages":[
                      {"role":"user","content":[{"type":"text","text":"Hi"}]},
                      {"role":"assistant","content":[
                       {"type":"thinking","thinking":"Look","signature":"s=="},
                       {"type":"tool_use","id":"toolu_1","name":"load_skill",
                        "input":{"name":"x"}}]},
                      {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1",
                       "content":"loaded","is_error":false}]},
                      {"role":"system","content":[
                       {"type":"tool_addition","tool":{"type":"tool_definition",
                        "definition":%s}},
                       {"type":"tool_addition","tool":{"type":"tool_definition",
                        "definition":%s}}]},
                      {"role":"assistant","content":[{"type":"text","text":"Hello"}]},
                      {"role":"user","content":[{"type":"text","text":"Hi"}]},
                      {"role":"system","content":[
                       {"type":"tool_addition","tool":{"type":"tool_definition",
                        "definition":%s}}]}]}""".formatted(definition("load_skill", "name"),
                    definition("search", "q"), definition("refund", "order"),
                    definition("send", "to"))), sent.body());
        }
    }

    @Test
    void onlyAddsToWhatWasSentBefore() throws Exception {
        ToolAddition first = new ToolAddition(3, List.of(SEARCH));
        List<ChatRequest> calls = List.of(
                request(List.of(HI, LOADS, LOADED)),
                request(List.of(HI, LOADS, LOADED), first),
                request(List.of(HI, LOADS, LOADED), first),
                request(List.of(HI, LOADS, LOADED, ANSWER, HI), first,
                        new ToolAddition(5, List.of(SEND))));
        try (LocalServer server = LocalServer.streams(DONE)) {
            ClaudeModel model = model(server.uri(), true);
            for (ChatRequest call : calls) {
                model.chat(call, delta -> { });
            }

            List<JsonNode> sent = server.received().stream()
                    .map(LocalServer.Received::body).toList();
            assertEquals(sent.get(1).toString(), sent.get(2).toString(), "A retry");
            for (int i = 1; i < sent.size(); i++) {
                assertEquals(sent.get(0).path("tools"), sent.get(i).path("tools"));
                assertEquals(sent.get(0).path("system"), sent.get(i).path("system"));
                List<JsonNode> before = messages(sent.get(i - 1));
                assertEquals(before, messages(sent.get(i)).subList(0, before.size()));
            }
        }
    }

    @Test
    void waitsForAPlaceThatClaudeAccepts() throws Exception {
        List<ChatRequest> calls = List.of(
                // After an answer: the next message from the user comes first.
                request(List.of(HI, ANSWER, HI), new ToolAddition(2, List.of(SEARCH))),
                // Between two messages from the user's side.
                request(List.of(HI, LOADS, LOADED, HI, ANSWER, HI),
                        new ToolAddition(3, List.of(SEARCH))),
                // Two additions that end up in one place share a message, in their order.
                request(List.of(HI, HI), new ToolAddition(1, List.of(SEARCH)),
                        new ToolAddition(2, List.of(SEND))));
        try (LocalServer server = LocalServer.streams(DONE)) {
            ClaudeModel model = model(server.uri(), true);
            for (ChatRequest call : calls) {
                model.chat(call, delta -> { });
            }
            List<List<String>> roles = server.received().stream()
                    .map(each -> messages(each.body()).stream()
                            .map(message -> message.path("role").asText()).toList())
                    .toList();
            assertEquals(List.of(
                    List.of("user", "assistant", "user", "system"),
                    List.of("user", "assistant", "user", "user", "system", "assistant", "user"),
                    List.of("user", "user", "system")), roles);
            JsonNode last = server.received().get(2).body();
            assertEquals("search",
                    last.at("/messages/2/content/0/tool/definition/name").asText());
            assertEquals("send",
                    last.at("/messages/2/content/1/tool/definition/name").asText());
        }
    }

    @Test
    void refusesAnAdditionWithNoPlace() throws Exception {
        try (LocalServer server = LocalServer.streams(DONE)) {
            ModelException e = assertThrows(ModelException.class, () ->
                    model(server.uri(), true).chat(request(List.of(HI, ANSWER),
                            new ToolAddition(2, List.of(SEARCH))), delta -> { }));
            assertFalse(e.retryable());
            assertTrue(e.getMessage().contains("after an answer"), e.getMessage());
            assertEquals(List.of(), server.received());
        }
    }

    @Test
    void requestsWithoutAddedToolsStayTheSame() throws Exception {
        try (LocalServer server = LocalServer.streams(DONE)) {
            ChatRequest request = request(List.of(HI, LOADS, LOADED));
            for (boolean on : List.of(false, true)) {
                model(server.uri(), on).chat(request, delta -> { });
                builder(server.uri(), "claude-opus-5-5").toolAdditions(on).refusalFallback(false)
                        .build().chat(request, delta -> { });
            }
            List<LocalServer.Received> sent = server.received();
            assertEquals(sent.get(0).body().toString(), sent.get(2).body().toString());
            assertEquals(List.of(FALLBACK_BETA), sent.get(0).headers().get("anthropic-beta"));
            assertEquals(List.of(FALLBACK_BETA), sent.get(2).headers().get("anthropic-beta"));
            assertEquals(sent.get(1).body().toString(), sent.get(3).body().toString());
            assertNull(sent.get(1).headers().get("anthropic-beta"));
            assertNull(sent.get(3).headers().get("anthropic-beta"));
        }
    }

    @Test
    void keepsTheBetasOfTheClient() throws Exception {
        try (LocalServer server = LocalServer.streams(DONE)) {
            ClaudeModel model = ClaudeModel.builder("claude-opus-5-5").toolAdditions(true)
                    .refusalFallback(false)
                    .client(AnthropicOkHttpClient.builder().apiKey("test").baseUrl(server.uri())
                            .putHeader("anthropic-beta", "mine-2026-01-01").build())
                    .build();
            model.chat(request(List.of(HI)), delta -> { });
            model.chat(request(List.of(HI), new ToolAddition(1, List.of(SEARCH))), d -> { });

            assertEquals(List.of("mine-2026-01-01"),
                    server.received().get(0).headers().get("anthropic-beta"));
            assertEquals(List.of("mine-2026-01-01," + TOOLS_BETA),
                    server.received().get(1).headers().get("anthropic-beta"));
        }
    }

    @Test
    void asksForNoFallbackThatRejectsAddedTools() throws Exception {
        try (LocalServer server = LocalServer.streams(DONE)) {
            ClaudeModel model =
                    builder(server.uri(), "claude-sonnet-5-5").toolAdditions(true).build();
            model.chat(request(List.of(HI)), delta -> { });
            model.chat(request(List.of(HI), new ToolAddition(1, List.of(SEARCH))), d -> { });

            assertEquals("default",
                    server.received().get(0).body().path("fallbacks").asText());
            LocalServer.Received added = server.received().get(1);
            assertTrue(added.body().path("fallbacks").isMissingNode());
            // Still needed to read the fallback blocks of earlier answers.
            assertEquals(List.of(FALLBACK_BETA + "," + TOOLS_BETA),
                    added.headers().get("anthropic-beta"));
        }
    }

    @Test
    void countsAddedTools() throws Exception {
        ChatRequest request = request(List.of(HI, LOADS, LOADED),
                new ToolAddition(3, List.of(SEARCH, REFUND)));
        try (LocalServer server = LocalServer.json(200, Map.of(), "{\"input_tokens\":321}")) {
            ClaudeModel model = model(server.uri(), true);
            assertEquals(OptionalLong.of(321), model.countTokens(request));
            assertThrows(ModelException.class, () -> model.chat(request, delta -> { }));

            LocalServer.Received count = server.received().get(0);
            LocalServer.Received chat = server.received().get(1);
            assertEquals("/v1/messages/count_tokens", count.path());
            ObjectNode expected = chat.body().deepCopy();
            expected.remove(List.of("max_tokens", "fallbacks", "stream"));
            assertEquals(expected, count.body());
            assertEquals("refund",
                    count.body().at("/messages/3/content/1/tool/definition/name").asText());
            assertEquals(List.of(FALLBACK_BETA + "," + TOOLS_BETA),
                    count.headers().get("anthropic-beta"));
        }
    }

    @Test
    void leavesTheCountToAnEstimateIfAddedToolsAreRejected() throws Exception {
        ChatRequest added = request(List.of(HI), new ToolAddition(1, List.of(SEARCH)));
        String error = "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Unexpected role\"}}";
        try (LocalServer server = LocalServer.json(400, Map.of(), error)) {
            ClaudeModel model = model(server.uri(), true);
            assertEquals(OptionalLong.empty(), model.countTokens(added));
            assertThrows(ModelException.class, () -> model.countTokens(request(List.of(HI))));
            assertThrows(ModelException.class, () -> model.chat(added, delta -> { }));
        }
        for (int status : List.of(401, 429, 500)) {
            try (LocalServer server = LocalServer.json(status, Map.of(), error)) {
                assertThrows(ModelException.class,
                        () -> model(server.uri(), true).countTokens(added));
            }
        }
    }

    private static List<JsonNode> messages(JsonNode body) {
        List<JsonNode> messages = new ArrayList<>();
        body.path("messages").forEach(messages::add);
        return messages;
    }

    private static ChatRequest request(List<Message> messages, ToolAddition... additions) {
        return new ChatRequest("Be brief", messages, List.of(LOAD), "{\"type\":\"object\"}", 100,
                List.of(additions));
    }

    private static ToolSpec tool(String name, String field) {
        return new ToolSpec(name, "Does " + name, "{\"type\":\"object\",\"properties\":{\""
                + field + "\":{\"type\":\"string\"}},\"required\":[\"" + field + "\"]}",
                ToolEffect.READ_ONLY);
    }

    private static String definition(String name, String field) {
        return """
                {"name":"%s","description":"Does %s","eager_input_streaming":true,
                 "input_schema":{"type":"object","properties":{"%s":{"type":"string"}},
                 "required":["%s"]}}""".formatted(name, name, field, field);
    }

    private static ClaudeModel model(String uri, boolean toolAdditions) {
        return builder(uri, "claude-opus-5-5").toolAdditions(toolAdditions).build();
    }

    private static ClaudeModel.Builder builder(String uri, String model) {
        return ClaudeModel.builder(model).client(AnthropicOkHttpClient.builder()
                .apiKey("test").baseUrl(uri).build());
    }
}
