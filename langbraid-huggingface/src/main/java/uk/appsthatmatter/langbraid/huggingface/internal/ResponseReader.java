// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface.internal;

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
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Reads a streamed Chat Completions answer, sent as server-sent events. */
final class ResponseReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String model;
    private final int callNumber;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    /** Tool calls by their index in the response, as their arguments arrive in pieces. */
    private final Map<Integer, Call> calls = new TreeMap<>();
    private String finishReason;
    private String answeredBy;
    private Usage usage = new Usage(0, 0);

    private static final class Call {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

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
            if (!line.startsWith("data:")) {
                continue;
            }
            String data = line.substring("data:".length()).trim();
            if (data.equals("[DONE]")) {
                return response();
            }
            JsonNode chunk = JSON.readTree(data);
            if (chunk.has("error")) {
                throw new ModelException("Hugging Face: " + errorText(chunk), false, null);
            }
            add(chunk, onDelta);
        }
        if (finishReason != null) {
            return response();
        }
        throw new ModelException("Hugging Face's response ended early", true, null);
    }

    /** The message in an error body, or the whole body if it has none. */
    static String errorText(String body) {
        try {
            return errorText(JSON.readTree(body));
        } catch (JsonProcessingException e) {
            return body;
        }
    }

    private static String errorText(JsonNode body) {
        JsonNode error = body.path("error");
        return error.isTextual() ? error.asText() : error.path("message").asText(body.toString());
    }

    private void add(JsonNode chunk, Consumer<ChatDelta> onDelta) {
        if (chunk.hasNonNull("model")) {
            answeredBy = chunk.get("model").asText();
        }
        JsonNode counts = chunk.path("usage");
        if (counts.isObject()) {
            usage = usage(counts);
        }
        for (JsonNode choice : chunk.path("choices")) {
            JsonNode delta = choice.path("delta");
            String thought = delta.hasNonNull("reasoning_content")
                    ? delta.get("reasoning_content").asText()
                    : delta.path("reasoning").asText("");
            if (!thought.isEmpty()) {
                reasoning.append(thought);
                onDelta.accept(new ChatDelta.Reasoning(thought));
            }
            String content = delta.path("content").asText("");
            if (!content.isEmpty()) {
                text.append(content);
                onDelta.accept(new ChatDelta.Text(content));
            }
            for (JsonNode piece : delta.path("tool_calls")) {
                Call call = calls.computeIfAbsent(
                        piece.path("index").asInt(calls.size()), index -> new Call());
                call.id += piece.path("id").asText("");
                call.name += piece.path("function").path("name").asText("");
                call.arguments.append(piece.path("function").path("arguments").asText(""));
            }
            if (choice.hasNonNull("finish_reason")) {
                finishReason = choice.get("finish_reason").asText();
            }
        }
    }

    /** Prompt tokens include the cached ones, which not every provider reports. */
    private static Usage usage(JsonNode counts) {
        long input = counts.path("prompt_tokens").asLong();
        long cached = counts.path("prompt_tokens_details").path("cached_tokens").asLong();
        return new Usage(input, counts.path("completion_tokens").asLong(),
                Math.min(cached, input), 0);
    }

    private ChatResponse response() throws ModelException {
        if (finishReason == null) {
            throw new ModelException("Hugging Face's response ended early", true, null);
        }
        List<Part> parts = new ArrayList<>();
        if (!reasoning.isEmpty()) {
            parts.add(new Part.Reasoning(reasoning.toString(), null));
        }
        if (!text.isEmpty()) {
            parts.add(new Part.Text(text.toString()));
        }
        int index = 0;
        for (Call call : calls.values()) {
            String arguments = call.arguments.isEmpty() ? "{}" : call.arguments.toString();
            parts.add(new Part.ToolCall(callId(call, index++), call.name, arguments, null));
        }
        return new ChatResponse(new Message(Message.Role.ASSISTANT, parts), stopReason(),
                usage, answeredBy == null ? model : answeredBy);
    }

    /**
     * Uses the provider's ID if it gives one. Otherwise makes one that is unique in the
     * conversation and the same every time, so that recorded requests can be replayed.
     */
    private String callId(Call call, int index) {
        return call.id.isEmpty() ? "call_" + callNumber + "_" + index : call.id;
    }

    /** Some providers say "stop" even when the model asks for tools. */
    private StopReason stopReason() {
        return switch (finishReason) {
            case "length" -> StopReason.MAX_TOKENS;
            case "content_filter" -> StopReason.REFUSED;
            case "tool_calls", "function_call" -> StopReason.TOOL_CALLS;
            case "stop", "eos_token" ->
                    calls.isEmpty() ? StopReason.COMPLETE : StopReason.TOOL_CALLS;
            default -> StopReason.OTHER;
        };
    }
}
