package uk.appsthatmatter.langbraid.spikes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Throwaway: Ollama through its native HTTP API. */
final class OllamaSpike implements ChatModel {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http = HttpClient.newHttpClient();
    private final URI chat;
    private final String model;
    private final int contextSize;

    OllamaSpike(String baseUrl, String model, int contextSize) {
        this.chat = URI.create(baseUrl + "/api/chat");
        this.model = model;
        this.contextSize = contextSize;
    }

    @Override
    public ModelInfo info() {
        return new ModelInfo("ollama", model, Set.of(ModelInfo.Capability.TOOLS));
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        try {
            HttpRequest post = HttpRequest.newBuilder(chat)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body(request)))
                    .build();
            HttpResponse<InputStream> response =
                    http.send(post, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                int status = response.statusCode();
                if (status != 200) {
                    throw new ModelException(
                            "Ollama returned " + status, status == 429 || status >= 500, null);
                }
                return read(in, onDelta);
            }
        } catch (IOException e) {
            throw new ModelException("Could not read from Ollama", true, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelException("Interrupted", false, e);
        }
    }

    private String body(ChatRequest request) throws IOException {
        ObjectNode body = JSON.createObjectNode().put("model", model).put("stream", true);
        body.put("think", true);
        body.putObject("options")
                .put("num_ctx", contextSize)
                .put("num_predict", request.maxOutputTokens())
                .put("temperature", 0)
                .put("seed", 1);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", request.instructions());
        for (Message message : request.messages()) {
            if (message.role() == Message.Role.TOOL) {
                for (Part part : message.parts()) {
                    Part.ToolResult result = (Part.ToolResult) part;
                    messages.addObject()
                            .put("role", "tool")
                            .put("tool_name", result.toolName())
                            .put("tool_call_id", result.callId())
                            .put("content", result.content());
                }
                continue;
            }
            boolean assistant = message.role() == Message.Role.ASSISTANT;
            ObjectNode out = messages.addObject()
                    .put("role", assistant ? "assistant" : "user")
                    .put("content", message.text());
            for (Part part : message.parts()) {
                if (part instanceof Part.Reasoning reasoning) {
                    out.put("thinking", reasoning.text());
                } else if (part instanceof Part.ToolCall call) {
                    ObjectNode sent = out.withArray("tool_calls").addObject().put("id", call.id());
                    sent.putObject("function")
                            .put("name", call.name())
                            .set("arguments", JSON.readTree(call.argumentsJson()));
                }
            }
        }
        ArrayNode tools = body.putArray("tools");
        for (ToolSpec tool : request.tools()) {
            tools.addObject().put("type", "function").putObject("function")
                    .put("name", tool.name())
                    .put("description", tool.description())
                    .set("parameters", JSON.readTree(tool.inputSchemaJson()));
        }
        return JSON.writeValueAsString(body);
    }

    private ChatResponse read(InputStream in, Consumer<ChatDelta> onDelta)
            throws IOException, ModelException {
        StringBuilder text = new StringBuilder();
        StringBuilder thinking = new StringBuilder();
        List<Part> calls = new ArrayList<>();
        BufferedReader lines =
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode chunk = JSON.readTree(line);
            if (chunk.has("error")) {
                throw new ModelException("Ollama: " + chunk.get("error").asText(), false, null);
            }
            JsonNode message = chunk.path("message");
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
                // Documented responses have no call ID, so make one when it is missing.
                String id = call.path("id").asText("");
                calls.add(new Part.ToolCall(
                        id.isEmpty() ? "call-" + UUID.randomUUID() : id,
                        call.path("function").path("name").asText(),
                        JSON.writeValueAsString(call.path("function").path("arguments")),
                        null));
            }
            if (chunk.path("done").asBoolean()) {
                return response(chunk, text.toString(), thinking.toString(), calls);
            }
        }
        throw new ModelException("Ollama's response ended early", true, null);
    }

    private ChatResponse response(JsonNode last, String text, String thinking, List<Part> calls) {
        List<Part> parts = new ArrayList<>();
        if (!thinking.isEmpty()) {
            parts.add(new Part.Reasoning(thinking, null));
        }
        if (!text.isEmpty()) {
            parts.add(new Part.Text(text));
        }
        parts.addAll(calls);
        String reason = last.path("done_reason").asText("");
        // Ollama reports "stop" even when the model asks for tools.
        StopReason stop = reason.equals("length") ? StopReason.MAX_TOKENS
                : !calls.isEmpty() ? StopReason.TOOL_CALLS
                : reason.equals("stop") ? StopReason.COMPLETE
                : StopReason.OTHER;
        return new ChatResponse(
                new Message(Message.Role.ASSISTANT, parts),
                stop,
                new Usage(last.path("prompt_eval_count").asLong(), last.path("eval_count").asLong()),
                last.path("model").asText(model));
    }
}
