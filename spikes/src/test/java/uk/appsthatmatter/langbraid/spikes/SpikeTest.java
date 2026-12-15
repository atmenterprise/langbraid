package uk.appsthatmatter.langbraid.spikes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ModelException;

class SpikeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String sse(String stopReason, String... blocks) {
        StringBuilder out = new StringBuilder();
        event(out, "message_start", """
                {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant",\
                "model":"claude-opus-5-5","content":[],"stop_reason":null,"stop_sequence":null,\
                "usage":{"input_tokens":10,"output_tokens":1,"cache_read_input_tokens":5}}}""");
        for (int i = 0; i < blocks.length; i++) {
            String[] lines = blocks[i].split("\n");
            event(out, "content_block_start",
                    "{\"type\":\"content_block_start\",\"index\":" + i
                            + ",\"content_block\":" + lines[0] + "}");
            for (int j = 1; j < lines.length; j++) {
                event(out, "content_block_delta",
                        "{\"type\":\"content_block_delta\",\"index\":" + i
                                + ",\"delta\":" + lines[j] + "}");
            }
            event(out, "content_block_stop",
                    "{\"type\":\"content_block_stop\",\"index\":" + i + "}");
        }
        event(out, "message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason
                        + "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":20}}");
        event(out, "message_stop", "{\"type\":\"message_stop\"}");
        return out.toString();
    }

    private static void event(StringBuilder out, String name, String data) {
        out.append("event: ").append(name).append("\ndata: ").append(data).append("\n\n");
    }

    private static String thinking(String text, String signature) {
        return """
                {"type":"thinking","thinking":"","signature":""}
                {"type":"thinking_delta","thinking":"%s"}
                {"type":"signature_delta","signature":"%s"}""".formatted(text, signature);
    }

    private static String toolUse(String id, String name, String firstHalf, String secondHalf) {
        return """
                {"type":"tool_use","id":"%s","name":"%s","input":{}}
                {"type":"input_json_delta","partial_json":%s}
                {"type":"input_json_delta","partial_json":%s}""".formatted(
                id, name, JSON.valueToTree(firstHalf), JSON.valueToTree(secondHalf));
    }

    private static ClaudeSpike claude(FakeServer server) {
        return new ClaudeSpike(AnthropicOkHttpClient.builder()
                .apiKey("test").baseUrl(server.url()).maxRetries(0).build(), "claude-opus-5-5");
    }

    /** Every request must repeat the one before it exactly, then add to the end. */
    private static void assertAppendOnly(List<JsonNode> requests) {
        for (int i = 1; i < requests.size(); i++) {
            JsonNode before = requests.get(i - 1);
            JsonNode after = requests.get(i);
            assertEquals(before.path("system"), after.path("system"));
            assertEquals(before.path("tools"), after.path("tools"));
            int shared = before.path("messages").size();
            assertTrue(after.path("messages").size() > shared);
            for (int m = 0; m < shared; m++) {
                // Compared as text so that a change in field order also fails.
                assertEquals(before.path("messages").get(m).toString(),
                        after.path("messages").get(m).toString());
            }
        }
    }

    private static void assertValidRecord(RunLog log) throws Exception {
        var schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(JSON.readTree(
                        Path.of("..", "spec", "run-record.schema.json").toFile()));
        assertEquals(List.of(), schema.validate(log.export()));
    }

    @Test
    void claudeGetsItsReasoningBackUnchanged() throws Exception {
        try (FakeServer server = new FakeServer()) {
            server.reply(200, "text/event-stream", sse("tool_use",
                            thinking("Find the warehouse", "sig-1=="),
                            "{\"type\":\"redacted_thinking\",\"data\":\"secret-1\"}",
                            toolUse("toolu_1", "find_warehouse", "{\"city\":", "\"Leeds\"}")))
                    .reply(200, "text/event-stream", sse("tool_use",
                            thinking("", "sig-2=="),
                            toolUse("toolu_2", "count_stock",
                                    "{\"warehouse_id\":\"W-7431\",", "\"product\":\"blue lamp\"}"),
                            toolUse("toolu_3", "count_stock", "{\"warehouse_id\":", "\"W-1\"}")))
                    .reply(200, "text/event-stream", sse("end_turn", """
                            {"type":"text","text":""}
                            {"type":"text_delta","text":"There are "}
                            {"type":"text_delta","text":"58."}"""));
            StringBuilder streamed = new StringBuilder();
            RunLog log = SpikeLoop.run(claude(server), 1000, delta -> {
                if (delta instanceof ChatDelta.Text text) {
                    streamed.append(text.text());
                }
            });

            assertEquals("There are 58.", log.answer());
            assertEquals("There are 58.", streamed.toString());
            assertEquals(3, server.requests.size());
            assertAppendOnly(server.requests);

            JsonNode messages = server.requests.get(2).path("messages");
            assertEquals(JSON.readTree("""
                    [{"type":"thinking","thinking":"Find the warehouse","signature":"sig-1=="},
                     {"type":"redacted_thinking","data":"secret-1"},
                     {"type":"tool_use","id":"toolu_1","name":"find_warehouse",
                      "input":{"city":"Leeds"}}]"""), messages.get(1).path("content"));
            assertEquals("sig-2==", messages.get(3).path("content").get(0)
                    .path("signature").asText());
            assertEquals("", messages.get(3).path("content").get(0).path("thinking").asText("?"));

            JsonNode results = messages.get(4).path("content");
            assertEquals("toolu_2", results.get(0).path("tool_use_id").asText());
            assertEquals("toolu_3", results.get(1).path("tool_use_id").asText());
            assertEquals(false, results.get(0).path("is_error").asBoolean());
            assertEquals(true, results.get(1).path("is_error").asBoolean());
            // op-4 and op-5 are the parallel tool calls, and both led to the last model call.
            JsonNode last = log.export().path("operations").path(5);
            assertEquals("model_call", last.path("type").asText());
            assertEquals(JSON.readTree("[\"op-4\",\"op-5\"]"), last.path("causedBy"));
            assertValidRecord(log);
        }
    }

    @Test
    void claudeSdkDoesNotRetry() throws Exception {
        try (FakeServer server = new FakeServer()) {
            server.reply(529, "application/json",
                    "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"\"}}");
            ModelException e = assertThrows(ModelException.class,
                    () -> SpikeLoop.run(claude(server), 1000, delta -> { }));
            assertTrue(e.retryable());
            assertEquals(1, server.requests.size());
        }
    }

    @Test
    void ollamaCompletesTheTask() throws Exception {
        String chunk = "{\"model\":\"m\",\"message\":{\"role\":\"assistant\",%s},\"done\":false}\n";
        String end = "{\"model\":\"m\",\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                + "\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":9,\"eval_count\":4}\n";
        String call = "\"content\":\"\",\"tool_calls\":[{\"function\":{\"name\":\"%s\","
                + "\"arguments\":%s}}]";
        try (FakeServer server = new FakeServer()) {
            server.reply(200, "application/x-ndjson",
                            chunk.formatted("\"content\":\"\",\"thinking\":\"Hmm\"")
                                    + chunk.formatted(call.formatted(
                                            "find_warehouse", "{\"city\":\"Leeds\"}")) + end)
                    .reply(200, "application/x-ndjson", chunk.formatted(call.formatted("count_stock",
                            "{\"warehouse_id\":\"W-7431\",\"product\":\"blue lamp\"}")) + end)
                    .reply(200, "application/x-ndjson", chunk.formatted("\"content\":\"58.\"") + end);
            RunLog log = SpikeLoop.run(new OllamaSpike(server.url(), "m", 8192), 1000, d -> { });

            assertEquals("58.", log.answer());
            assertAppendOnly(server.requests);
            assertEquals(8192, server.requests.getFirst().path("options").path("num_ctx").asInt());
            JsonNode messages = server.requests.get(1).path("messages");
            assertEquals("Hmm", messages.get(2).path("thinking").asText());
            assertEquals("find_warehouse", messages.get(3).path("tool_name").asText());
            assertValidRecord(log);
        }
    }

    @Test
    void ollamaStreamThatStopsEarlyIsAnError() throws Exception {
        try (FakeServer server = new FakeServer()) {
            server.reply(200, "application/x-ndjson",
                    "{\"message\":{\"content\":\"Partial\"},\"done\":false}\n");
            ModelException e = assertThrows(ModelException.class, () -> SpikeLoop.run(
                    new OllamaSpike(server.url(), "m", 8192), 1000, d -> { }));
            assertTrue(e.retryable());
        }
    }

    @Test
    void badToolArgumentsNeverReachTheTool() {
        for (String arguments : List.of("{\"city\":", "{}", "{\"city\":5}", "[]")) {
            Part.ToolResult result = SpikeLoop.execute(
                    new Part.ToolCall("1", "find_warehouse", arguments, null));
            assertTrue(result.error(), arguments);
        }
    }
}
