package uk.appsthatmatter.langbraid.spikes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Throwaway: keeps a run in memory and exports it in the draft run record format. */
final class RunLog {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ModelInfo model;
    private final String instructions;
    private final List<ToolSpec> tools;
    private final int maxOutputTokens;
    private final String runId = UUID.randomUUID().toString();
    private final Instant started = Instant.now();
    private final List<Message> messages = new ArrayList<>();
    private final Map<String, ObjectNode> operations = new LinkedHashMap<>();
    private long inputTokens;
    private long outputTokens;
    private String answer;

    RunLog(ModelInfo model, String instructions, List<ToolSpec> tools, int maxOutputTokens) {
        this.model = model;
        this.instructions = instructions;
        this.tools = tools;
        this.maxOutputTokens = maxOutputTokens;
    }

    List<Message> messages() {
        return List.copyOf(messages);
    }

    String answer() {
        return answer;
    }

    void append(Message message) {
        messages.add(message);
    }

    String modelStarted(List<String> causes) {
        ObjectNode operation = start("model_call", causes);
        operation.put("provider", model.provider()).put("model", model.model());
        operation.putObject("request")
                .put("messageCount", messages.size())
                .put("maxOutputTokens", maxOutputTokens);
        return operation.get("id").asText();
    }

    void modelFinished(String id, ChatResponse response) {
        ObjectNode operation = finish(id, "succeeded");
        operation.put("model", response.model());
        operation.putArray("attempts").addObject()
                .put("startedAt", operation.get("startedAt").asText())
                .put("endedAt", operation.get("endedAt").asText())
                .put("outcome", "succeeded");
        operation.put("responseMessage", messages.size())
                .put("stopReason", response.stopReason().name().toLowerCase(Locale.ROOT));
        operation.set("usage", usage(
                response.usage().inputTokens(), response.usage().outputTokens()));
        inputTokens += response.usage().inputTokens();
        outputTokens += response.usage().outputTokens();
        messages.add(response.message());
    }

    String toolStarted(String modelCall, Part.ToolCall call) {
        ObjectNode operation = start("tool_call", List.of(modelCall));
        String effect = tools.stream().filter(t -> t.name().equals(call.name())).findFirst()
                .map(t -> t.effect().name()).orElse("SIDE_EFFECT");
        operation.put("toolCallId", call.id())
                .put("tool", call.name())
                .put("effect", effect.toLowerCase(Locale.ROOT));
        operation.set("arguments", recorded(json(call.argumentsJson())));
        return operation.get("id").asText();
    }

    void toolFinished(String id, Part.ToolResult result) {
        finish(id, result.error() ? "failed" : "succeeded")
                .set("result", recorded(JSON.valueToTree(result.content())));
    }

    void completed(String text) {
        answer = text;
    }

    ObjectNode export() {
        ObjectNode record = JSON.createObjectNode()
                .put("format", "langbraid.run-record")
                .put("version", "0.1-draft");
        ObjectNode run = record.putObject("run").put("id", runId);
        run.putObject("agent").put("name", "m0-spike").put("fingerprint", fingerprint());
        run.put("status", "completed")
                .put("startedAt", started.toString())
                .put("endedAt", Instant.now().toString());
        run.set("output", recorded(JSON.valueToTree(answer)));
        run.set("usage", usage(inputTokens, outputTokens));
        ObjectNode conversation = record.putObject("conversation");
        conversation.set("instructions", recorded(JSON.valueToTree(instructions)));
        ArrayNode toolList = conversation.putArray("tools");
        for (ToolSpec tool : tools) {
            toolList.addObject()
                    .put("name", tool.name())
                    .put("description", tool.description())
                    .put("effect", tool.effect().name().toLowerCase(Locale.ROOT))
                    .set("inputSchema", json(tool.inputSchemaJson()));
        }
        ArrayNode list = conversation.putArray("messages");
        for (Message message : messages) {
            ObjectNode out = list.addObject()
                    .put("role", message.role().name().toLowerCase(Locale.ROOT));
            ArrayNode parts = out.putArray("parts");
            message.parts().forEach(part -> parts.add(part(part)));
        }
        record.putArray("operations").addAll(operations.values());
        return record;
    }

    private static ObjectNode part(Part part) {
        ObjectNode out = JSON.createObjectNode();
        switch (part) {
            case Part.Text text ->
                    out.put("type", "text").set("text", recorded(JSON.valueToTree(text.text())));
            case Part.Reasoning reasoning -> out.put("type", "reasoning")
                    .set("text", reasoning.text().isEmpty()
                            ? JSON.createObjectNode().put("state", "not_recorded")
                                    .put("reason", "The provider returned no readable reasoning.")
                            : recorded(JSON.valueToTree(reasoning.text())));
            case Part.ToolCall call -> out.put("type", "tool_call")
                    .put("toolCallId", call.id())
                    .put("name", call.name())
                    .set("arguments", recorded(json(call.argumentsJson())));
            case Part.ToolResult result -> out.put("type", "tool_result")
                    .put("toolCallId", result.callId())
                    .put("isError", result.error())
                    .set("content", recorded(JSON.valueToTree(result.content())));
            case Part.Opaque opaque ->
                    out.put("type", "opaque").put("provider", opaque.providerData().provider());
        }
        return out;
    }

    private ObjectNode start(String type, List<String> causes) {
        String id = "op-" + (operations.size() + 1);
        ObjectNode operation = JSON.createObjectNode().put("id", id);
        if (!causes.isEmpty()) {
            ArrayNode causedBy = operation.putArray("causedBy");
            causes.forEach(causedBy::add);
        }
        operation.put("type", type)
                .put("status", "running")
                .put("startedAt", Instant.now().toString());
        operations.put(id, operation);
        return operation;
    }

    private ObjectNode finish(String id, String status) {
        return operations.get(id).put("status", status).put("endedAt", Instant.now().toString());
    }

    private static ObjectNode recorded(JsonNode value) {
        ObjectNode captured = JSON.createObjectNode().put("state", "recorded");
        captured.set("value", value);
        return captured;
    }

    private static ObjectNode usage(long input, long output) {
        return JSON.createObjectNode().put("inputTokens", input).put("outputTokens", output);
    }

    /** Arguments that are not valid JSON are kept as text. */
    private static JsonNode json(String value) {
        try {
            return JSON.readTree(value);
        } catch (JsonProcessingException e) {
            return JSON.valueToTree(value);
        }
    }

    private String fingerprint() {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((instructions + tools).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
