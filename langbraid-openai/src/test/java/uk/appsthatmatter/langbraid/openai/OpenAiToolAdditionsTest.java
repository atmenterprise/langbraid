// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.client.okhttp.OpenAIOkHttpClient;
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
class OpenAiToolAdditionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REASONING = "{\"type\":\"reasoning\",\"id\":\"rs_1\","
            + "\"summary\":[],\"encrypted_content\":\"secret\"}";
    private static final String DONE = completed("""
            [{"type":"message","id":"msg_1","role":"assistant",\
            "content":[{"type":"output_text","text":"Done"}]}]""");
    private static final ToolSpec LOAD = tool("load_skill", "name");
    private static final ToolSpec SEARCH = tool("search", "q");
    private static final ToolSpec REFUND = tool("refund", "order");
    private static final ToolSpec SEND = tool("send", "to");

    private static final Message HI = Message.user("Hi");
    private static final Message LOADS = new Message(Message.Role.ASSISTANT, List.of(
            new Part.Reasoning("", new ProviderData("openai", REASONING)),
            new Part.ToolCall("call_1", "load_skill", "{\"name\":\"x\"}", null)));
    private static final Message LOADED = new Message(Message.Role.TOOL,
            List.of(new Part.ToolResult("call_1", "load_skill", "loaded", false)));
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
    void sendsToolsAtTheirPlaceInTheConversation() throws Exception {
        ChatRequest request = request(List.of(HI, LOADS, LOADED, ANSWER, HI),
                new ToolAddition(3, List.of(SEARCH, REFUND)), new ToolAddition(5, List.of(SEND)));
        String calls = completed("""
                [{"type":"function_call","id":"fc_1","call_id":"call_2","name":"refund",\
                "arguments":"{\\"order\\":\\"1\\"}"}]""");
        try (LocalServer server = LocalServer.streams(calls)) {
            ChatResponse response =
                    model(server.uri(), true).chat(request, delta -> { });

            assertEquals("refund", response.message().toolCalls().getFirst().name());
            assertEquals(JSON.readTree("""
                    {"model":"m","store":false,"max_output_tokens":100,"stream":true,
                     "instructions":"Be brief","reasoning":{"summary":"auto"},
                     "include":["reasoning.encrypted_content"],
                     "text":{"format":{"type":"json_schema","name":"output","strict":false,
                      "schema":{"type":"object"}}},
                     "tools":[%s],
                     "input":[
                      {"type":"message","role":"user",
                       "content":[{"type":"input_text","text":"Hi"}]},
                      %s,
                      {"type":"function_call","call_id":"call_1","name":"load_skill",
                       "arguments":"{\\"name\\":\\"x\\"}"},
                      {"type":"function_call_output","call_id":"call_1","output":"loaded"},
                      {"type":"additional_tools","role":"developer","tools":[%s,%s]},
                      {"type":"message","role":"assistant",
                       "content":[{"type":"output_text","text":"Hello"}]},
                      {"type":"message","role":"user",
                       "content":[{"type":"input_text","text":"Hi"}]},
                      {"type":"additional_tools","role":"developer","tools":[%s]}]}"""
                    .formatted(definition("load_skill", "name"), REASONING,
                            definition("search", "q"), definition("refund", "order"),
                            definition("send", "to"))),
                    server.received().getFirst().body());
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
            OpenAiModel model = model(server.uri(), true);
            for (ChatRequest call : calls) {
                model.chat(call, delta -> { });
            }

            List<JsonNode> sent = server.received().stream()
                    .map(LocalServer.Received::body).toList();
            assertEquals(sent.get(1).toString(), sent.get(2).toString(), "A retry");
            for (int i = 1; i < sent.size(); i++) {
                assertEquals(sent.get(0).path("tools"), sent.get(i).path("tools"));
                assertEquals(sent.get(0).path("instructions"), sent.get(i).path("instructions"));
                List<JsonNode> before = input(sent.get(i - 1));
                assertEquals(before, input(sent.get(i)).subList(0, before.size()));
            }
        }
    }

    @Test
    void requestsWithoutAddedToolsStayTheSame() throws Exception {
        try (LocalServer server = LocalServer.streams(DONE)) {
            ChatRequest request = request(List.of(HI, LOADS, LOADED));
            model(server.uri(), false).chat(request, delta -> { });
            model(server.uri(), true).chat(request, delta -> { });
            assertEquals(server.received().get(0).body().toString(),
                    server.received().get(1).body().toString());
        }
    }

    @Test
    void countsAddedTools() throws Exception {
        ChatRequest request = request(List.of(HI, LOADS, LOADED),
                new ToolAddition(3, List.of(SEARCH, REFUND)));
        String counted = "{\"object\":\"response.input_tokens\",\"input_tokens\":321}";
        try (LocalServer server = LocalServer.json(200, Map.of(), counted)) {
            OpenAiModel model = model(server.uri(), true);
            assertEquals(OptionalLong.of(321), model.countTokens(request));
            assertThrows(ModelException.class, () -> model.chat(request, delta -> { }));

            LocalServer.Received count = server.received().get(0);
            assertEquals("/v1/responses/input_tokens", count.path());
            ObjectNode expected = server.received().get(1).body().deepCopy();
            expected.remove(List.of("store", "max_output_tokens", "include", "stream"));
            assertEquals(expected, count.body());
            assertEquals("refund", count.body().at("/input/4/tools/1/name").asText());
        }
    }

    @Test
    void leavesTheCountToAnEstimateIfAddedToolsAreRejected() throws Exception {
        ChatRequest added = request(List.of(HI), new ToolAddition(1, List.of(SEARCH)));
        String error = "{\"error\":{\"type\":\"invalid_request_error\","
                + "\"message\":\"Unknown item\"}}";
        try (LocalServer server = LocalServer.json(400, Map.of(), error)) {
            OpenAiModel model = model(server.uri(), true);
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

    private static String completed(String output) {
        return "event: response.completed\ndata: {\"type\":\"response.completed\","
                + "\"response\":{\"id\":\"resp_1\",\"status\":\"completed\","
                + "\"model\":\"m-2026\",\"output\":" + output
                + ",\"usage\":{\"input_tokens\":10,\"output_tokens\":2}}}\n\n";
    }

    private static List<JsonNode> input(JsonNode body) {
        List<JsonNode> items = new ArrayList<>();
        body.path("input").forEach(items::add);
        return items;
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
                {"type":"function","name":"%s","description":"Does %s","strict":false,
                 "parameters":{"type":"object","properties":{"%s":{"type":"string"}},
                 "required":["%s"]}}""".formatted(name, name, field, field);
    }

    private static OpenAiModel model(String uri, boolean toolAdditions) {
        return OpenAiModel.builder("m").toolAdditions(toolAdditions)
                .client(OpenAIOkHttpClient.builder().apiKey("test").baseUrl(uri + "/v1").build())
                .build();
    }
}
