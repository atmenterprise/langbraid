package uk.appsthatmatter.langbraid.spikes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Throwaway: the smallest loop that exercises the message model. Knows nothing about providers. */
final class SpikeLoop {

    record SpikeTool(ToolSpec spec, Function<JsonNode, String> body) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_MODEL_CALLS = 8;

    static final String INSTRUCTIONS =
            "Use the tools to find the answer. Never guess. Reply with one short sentence.";
    static final String QUESTION = "How many blue lamps are in stock at the Leeds warehouse?";

    /** The second tool needs an ID that only the first can supply. */
    static final List<SpikeTool> TOOLS = List.of(
            new SpikeTool(
                    new ToolSpec("find_warehouse", "Find the ID of the warehouse in a city.",
                            """
                            {"type":"object","properties":{"city":{"type":"string"}},\
                            "required":["city"],"additionalProperties":false}""",
                            ToolEffect.READ_ONLY),
                    in -> in.get("city").asText().equalsIgnoreCase("Leeds")
                            ? "W-7431" : "No warehouse in that city"),
            new SpikeTool(
                    new ToolSpec("count_stock", "Count the units of a product in a warehouse.",
                            """
                            {"type":"object","properties":{"warehouse_id":{"type":"string",\
                            "description":"An ID returned by find_warehouse"},\
                            "product":{"type":"string"}},\
                            "required":["warehouse_id","product"],"additionalProperties":false}""",
                            ToolEffect.READ_ONLY),
                    in -> in.get("warehouse_id").asText().equals("W-7431")
                            ? "58 units"
                            : "Unknown warehouse ID. Get the ID from find_warehouse, then try again."));

    private SpikeLoop() {}

    static RunLog run(ChatModel model, int maxOutputTokens, Consumer<ChatDelta> onDelta)
            throws ModelException {
        List<ToolSpec> specs = TOOLS.stream().map(SpikeTool::spec).toList();
        RunLog log = new RunLog(model.info(), INSTRUCTIONS, specs, maxOutputTokens);
        log.append(Message.user(QUESTION));
        List<String> causes = List.of();
        for (int i = 0; i < MAX_MODEL_CALLS; i++) {
            String modelCall = log.modelStarted(causes);
            ChatResponse response = model.chat(
                    new ChatRequest(INSTRUCTIONS, log.messages(), specs, null, maxOutputTokens), onDelta);
            log.modelFinished(modelCall, response);
            if (response.stopReason() == StopReason.COMPLETE) {
                log.completed(response.message().text());
                return log;
            }
            if (response.stopReason() != StopReason.TOOL_CALLS) {
                throw new IllegalStateException("Stopped early: " + response.stopReason());
            }
            causes = runTools(response.message().toolCalls(), modelCall, log);
        }
        throw new IllegalStateException("Too many model calls");
    }

    /** Runs calls in parallel. Results keep the model's order and go in a single message. */
    private static List<String> runTools(
            List<Part.ToolCall> calls, String modelCall, RunLog log) {
        List<String> operations = calls.stream().map(c -> log.toolStarted(modelCall, c)).toList();
        List<Part> results = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Part.ToolResult>> running =
                    calls.stream().map(call -> threads.submit(() -> execute(call))).toList();
            for (int i = 0; i < running.size(); i++) {
                Part.ToolResult result = await(running.get(i));
                log.toolFinished(operations.get(i), result);
                results.add(result);
            }
        }
        log.append(new Message(Message.Role.TOOL, results));
        return operations;
    }

    private static Part.ToolResult await(Future<Part.ToolResult> result) {
        try {
            return result.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    static Part.ToolResult execute(Part.ToolCall call) {
        SpikeTool tool = TOOLS.stream()
                .filter(t -> t.spec().name().equals(call.name())).findFirst().orElse(null);
        if (tool == null) {
            return new Part.ToolResult(call.id(), call.name(), "Unknown tool", true);
        }
        try {
            JsonNode arguments = JSON.readTree(call.argumentsJson());
            var problems = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(tool.spec().inputSchemaJson())
                    .validate(arguments);
            if (!problems.isEmpty()) {
                return new Part.ToolResult(
                        call.id(), call.name(), "Invalid arguments: " + problems, true);
            }
            return new Part.ToolResult(call.id(), call.name(), tool.body().apply(arguments), false);
        } catch (JsonProcessingException e) {
            return new Part.ToolResult(call.id(), call.name(), "Arguments are not JSON", true);
        }
    }
}
