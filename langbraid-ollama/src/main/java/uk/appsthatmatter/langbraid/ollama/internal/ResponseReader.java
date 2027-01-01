// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Reads Ollama's streamed answer, one JSON object per line. */
final class ResponseReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String model;
    private final int callNumber;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder thinking = new StringBuilder();
    private final List<Part.ToolCall> calls = new ArrayList<>();

    /**
     * The number of messages in the request, or the next one that no tool call in it was named
     * with. A conversation gets shorter when a summary replaces the older part of it.
     */
    static int callNumber(ChatRequest request) {
        int number = request.messages().size();
        while (isUsed(request, "call_" + number + "_")) {
            number++;
        }
        return number;
    }

    private static boolean isUsed(ChatRequest request, String prefix) {
        return request.messages().stream().flatMap(message -> message.toolCalls().stream())
                .anyMatch(call -> call.id().startsWith(prefix));
    }

    /** @param callNumber what {@link #callNumber} returns, used to name tool calls */
    ResponseReader(String model, int callNumber) {
        this.model = model;
        this.callNumber = callNumber;
    }

    ChatResponse read(InputStream body, Consumer<ChatDelta> onDelta)
            throws IOException, ModelException {
        BufferedReader lines =
                new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode chunk = JSON.readTree(line);
            if (chunk.has("error")) {
                throw new ModelException("Ollama: " + chunk.get("error").asText(), false, null);
            }
            add(chunk.path("message"), onDelta);
            if (chunk.path("done").asBoolean()) {
                return response(chunk);
            }
        }
        throw new ModelException("Ollama's response ended early", true, null);
    }

    /** The message in an error body, or the whole body if it has none. */
    static String errorText(String body) {
        try {
            return JSON.readTree(body).path("error").asText(body);
        } catch (JsonProcessingException e) {
            return body;
        }
    }

    private void add(JsonNode message, Consumer<ChatDelta> onDelta) {
        String thought = message.path("thinking").asText("");
        if (!thought.isEmpty()) {
            thinking.append(thought);
            onDelta.accept(new ChatDelta.Reasoning(thought));
        }
        String content = message.path("content").asText("");
        if (!content.isEmpty()) {
            text.append(content);
            onDelta.accept(new ChatDelta.Text(content));
        }
        for (JsonNode call : message.path("tool_calls")) {
            JsonNode function = call.path("function");
            calls.add(new Part.ToolCall(
                    callId(call), function.path("name").asText(),
                    function.path("arguments").toString(), null));
        }
    }

    /**
     * Uses Ollama's ID if it gives one. Otherwise makes one that is unique in the conversation
     * and the same every time, so that recorded requests can be replayed.
     */
    private String callId(JsonNode call) {
        String id = call.path("id").asText("");
        return id.isEmpty() ? "call_" + callNumber + "_" + calls.size() : id;
    }

    private ChatResponse response(JsonNode last) {
        List<Part> parts = new ArrayList<>();
        if (!thinking.isEmpty()) {
            parts.add(new Part.Reasoning(thinking.toString(), null));
        }
        if (!text.isEmpty()) {
            parts.add(new Part.Text(text.toString()));
        }
        parts.addAll(calls);
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, parts),
                stopReason(last.path("done_reason").asText("")),
                new Usage(last.path("prompt_eval_count").asLong(), last.path("eval_count").asLong()),
                last.path("model").asText(model));
    }

    /** Ollama says "stop" even when the model asks for tools. */
    private StopReason stopReason(String reason) {
        if (reason.equals("length")) {
            return StopReason.MAX_TOKENS;
        }
        if (!calls.isEmpty()) {
            return StopReason.TOOL_CALLS;
        }
        return reason.equals("stop") ? StopReason.COMPLETE : StopReason.OTHER;
    }
}
