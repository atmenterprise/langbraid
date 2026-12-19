// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

/** Builds Claude streaming responses for tests. */
final class Sse {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Sse() {}

    /** A complete response. Each block is its start event followed by its deltas. */
    static String response(String stopReason, String usage, List<List<String>> blocks) {
        StringBuilder out = new StringBuilder();
        event(out, "message_start", """
                {"type":"message_start","message":{"id":"msg_1","type":"message",\
                "role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":null,\
                "stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1,\
                "cache_read_input_tokens":5,"cache_creation_input_tokens":2}}}""");
        for (int i = 0; i < blocks.size(); i++) {
            List<String> block = blocks.get(i);
            event(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":"
                    + i + ",\"content_block\":" + block.getFirst() + "}");
            for (String delta : block.subList(1, block.size())) {
                event(out, "content_block_delta", "{\"type\":\"content_block_delta\","
                        + "\"index\":" + i + ",\"delta\":" + delta + "}");
            }
            event(out, "content_block_stop",
                    "{\"type\":\"content_block_stop\",\"index\":" + i + "}");
        }
        event(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\""
                + stopReason + "\",\"stop_sequence\":null},\"usage\":" + usage + "}");
        event(out, "message_stop", "{\"type\":\"message_stop\"}");
        return out.toString();
    }

    static String response(String stopReason, List<List<String>> blocks) {
        return response(stopReason, "{\"output_tokens\":20}", blocks);
    }

    static List<String> thinking(String text, String signature) {
        return List.of("{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}",
                "{\"type\":\"thinking_delta\",\"thinking\":" + quote(text) + "}",
                "{\"type\":\"signature_delta\",\"signature\":" + quote(signature) + "}");
    }

    static List<String> text(String text) {
        return List.of("{\"type\":\"text\",\"text\":\"\"}",
                "{\"type\":\"text_delta\",\"text\":" + quote(text) + "}");
    }

    static List<String> toolUse(String id, String name, String arguments) {
        return List.of("{\"type\":\"tool_use\",\"id\":" + quote(id) + ",\"name\":" + quote(name)
                        + ",\"input\":{}}",
                "{\"type\":\"input_json_delta\",\"partial_json\":" + quote(arguments) + "}");
    }

    /** A block with no deltas, such as {@code redacted_thinking} or {@code fallback}. */
    static List<String> block(String json) {
        return List.of(json);
    }

    private static String quote(String text) {
        return JSON.valueToTree(text).toString();
    }

    private static void event(StringBuilder out, String name, String data) {
        out.append("event: ").append(name).append("\ndata: ").append(data).append("\n\n");
    }
}
