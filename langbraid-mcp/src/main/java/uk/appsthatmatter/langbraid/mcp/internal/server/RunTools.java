// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.server.internal.ApiException;

/**
 * The tools hosts see: one for each agent or graph, one that continues a run, and one that
 * cancels it. Every failure is an answer that says what to do, without the error's own text.
 */
public final class RunTools {

    public static final String CONTINUE = "continue_run";
    public static final String CANCEL = "cancel_run";
    /** Names that agents and graphs can't have. */
    public static final Set<String> RESERVED = Set.of(CONTINUE, CANCEL);

    static final String IDEMPOTENCY_KEY = "uk.appsthatmatter.langbraid/idempotency-key";

    private static final Logger LOG = LoggerFactory.getLogger(RunTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private static final String RUN_SCHEMA = """
            {"type": "object",
             "properties": {
               "runId": {"type": "string"},
               "status": {"type": "string", "description": "completed, awaiting_decision, running, \
            interrupted, failed, limit_reached, cancelled or deleted"},
               "output": {"description": "What the run returned, if it completed"},
               "pending": {"type": "array", "description": "The calls that wait for a decision",
                 "items": {"type": "object"}},
               "limit": {"type": "object", "description": "The limit that stopped the run"}},
             "required": ["runId", "status"]}""";
    private static final String RUN_ID = """
            "runId": {"type": "string", "description": "The run's ID"}""";
    private static final String RESUME = """
            "resume": {"type": "boolean", "description": "Goes on with a run whose status is \
            interrupted"}""";
    private static final String DECISIONS = """
            "decisions": {"type": "array", "description": "What the user decided about calls that \
            wait. Never decide without asking the user.",
              "items": {"type": "object",
                "properties": {
                  "callId": {"type": "string"},
                  "outcome": {"type": "string",
                    "enum": ["approve", "reject", "replace_arguments"]},
                  "reason": {"type": "string", "description": "Why. A rejection's is sent to \
            the agent."},
                  "arguments": {"description": "The new arguments, for replace_arguments"}},
                "required": ["callId", "outcome"]}}""";

    private final Map<String, Offer> offers = new LinkedHashMap<>();
    private final Map<String, ToolDefinition> definitions = new LinkedHashMap<>();
    private final ServedRuns runs;
    private final boolean acceptsDecisions;

    public RunTools(List<Offer> offers, ServedRuns runs, boolean acceptsDecisions) {
        this.runs = runs;
        this.acceptsDecisions = acceptsDecisions;
        Map<String, Object> run = map(RUN_SCHEMA);
        for (Offer offer : offers) {
            this.offers.put(offer.name(), offer);
            add(new ToolDefinition(offer.name(), offer.description() + " If the result's status is"
                    + " not completed, it has a run ID to call " + CONTINUE + " with.",
                    map(offer.inputSchema()), run, false, true));
        }
        add(new ToolDefinition(CONTINUE, "Waits for a run that was started before, and returns its"
                + " result or what it waits for." + (acceptsDecisions
                        ? " Also passes on the user's decisions about calls that wait for one."
                        : ""),
                object(acceptsDecisions
                        ? List.of(RUN_ID, RESUME, DECISIONS)
                        : List.of(RUN_ID, RESUME)),
                run, false, true));
        add(new ToolDefinition(CANCEL, "Stops a run that is running. What it already did isn't"
                + " undone.", object(List.of(RUN_ID)), run, true, false));
    }

    /** The tools the caller may use. */
    List<ToolDefinition> list(Caller caller) {
        return definitions.values().stream().filter(tool -> isOffered(caller, tool.name()))
                .toList();
    }

    List<ToolDefinition> all() {
        return List.copyOf(definitions.values());
    }

    /** Whether there is such a tool, and the caller may use it. */
    boolean isOffered(Caller caller, String tool) {
        return definitions.containsKey(tool)
                && (!offers.containsKey(tool) || runs.canStart(caller, tool));
    }

    Reply call(Caller caller, String tool, Map<String, Object> arguments,
            Map<String, Object> meta) {
        try {
            JsonNode given = JSON.valueToTree(arguments == null ? Map.of() : arguments);
            return switch (tool) {
                case CONTINUE -> resume(caller, given);
                case CANCEL -> cancel(caller, runId(given));
                default -> start(caller, offers.get(tool), given, key(meta));
            };
        } catch (ApiException e) {
            return Reply.error(e.status() == 404 ? "There is no such run." : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Reply.error("The server is stopping.");
        } catch (RuntimeException e) {
            LOG.warn("A call of the MCP tool {} failed", tool, e);
            return Reply.error("The server failed.");
        }
    }

    private Reply start(Caller caller, Offer offer, JsonNode arguments, String key)
            throws InterruptedException {
        String run;
        try {
            run = runs.start(caller, offer.name(), offer.input(arguments), key);
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warn("Starting {} failed", offer.name(), e);
            return Reply.error("The server failed, and the run may have started. Don't call "
                    + offer.name() + " again without asking the user.");
        }
        try {
            return describe(caller, runs.await(caller, run), false);
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.warn("Run {} could not be read", run, e);
            return Reply.error("Run " + run + " was started, but the server couldn't read how it"
                    + " is. Call " + CONTINUE + " with this run ID. Don't start it again.");
        }
    }

    private Reply resume(Caller caller, JsonNode arguments) throws InterruptedException {
        String run = runId(arguments);
        JsonNode decisions = arguments.path("decisions");
        // Refuses a run the caller may not see before anything else is said about it.
        runs.describe(caller, run);
        if (!decisions.isMissingNode() && !decisions.isNull() && !decisions.isArray()) {
            throw ApiException.badRequest("decisions is a list");
        }
        if (!decisions.isEmpty()) {
            if (!acceptsDecisions) {
                throw new ApiException(403, "forbidden",
                        "This server doesn't take decisions from MCP hosts");
            }
            try {
                runs.decide(caller, run, checked(decisions));
            } catch (ApiException e) {
                if (e.status() != 409) {
                    throw e;
                }
                // Perhaps the same call again, whose first answer was lost.
                return Reply.error(e.getMessage() + ". Its status is "
                        + runs.describe(caller, run).path("status").asText() + ". Call " + CONTINUE
                        + " without decisions to see it.");
            }
        } else if (arguments.path("resume").asBoolean()) {
            runs.resume(caller, run);
        }
        return describe(caller, runs.await(caller, run), false);
    }

    private Reply cancel(Caller caller, String run) throws InterruptedException {
        runs.cancel(caller, run);
        return describe(caller, runs.await(caller, run), true);
    }

    private Reply describe(Caller caller, ObjectNode run, boolean cancelling) {
        String id = run.path("id").asText();
        String status = run.path("status").asText();
        ObjectNode structured = JSON.createObjectNode().put("runId", id).put("status", status);
        String text = switch (status) {
            case "completed" -> {
                JsonNode output = run.at("/output/value");
                structured.set("output", output.isMissingNode() ? null : output);
                yield output.isTextual() ? output.asText() : write(output);
            }
            case "awaiting_decision" -> {
                structured.set("pending", run.path("pending"));
                yield waiting(id, run.path("pending"), runs.canDecide(caller, run));
            }
            case "running" -> "Run " + id + " is still running. Call " + CONTINUE
                    + " with this run ID to wait for it. Don't start it again.";
            case "interrupted" -> "Run " + id + " was interrupted, because the server that ran it"
                    + " stopped. Call " + CONTINUE + " with this run ID and resume: true to go on.";
            case "limit_reached" -> {
                structured.set("limit", run.path("limit"));
                yield "Run " + id + " stopped at its limit of "
                        + run.at("/limit/name").asText().replace('_', ' ') + ".";
            }
            case "cancelled" -> "Run " + id + " was cancelled.";
            case "deleted" -> "Run " + id + " was deleted.";
            // The error's text can hold what only the application should see.
            default -> "Run " + id + " failed. The application's log and the run's record say why.";
        };
        boolean isError = switch (status) {
            case "completed", "awaiting_decision", "running", "interrupted" -> false;
            case "cancelled" -> !cancelling;
            default -> true;
        };
        return new Reply(isError, text, JSON.convertValue(structured, MAP));
    }

    private String waiting(String id, JsonNode pending, boolean canDecide) {
        StringBuilder text = new StringBuilder("Run " + id
                + " is paused until these calls are decided:\n");
        for (JsonNode call : pending) {
            text.append("- call ").append(call.path("callId").asText()).append(", ")
                    .append(call.path("tool").asText()).append(" with ")
                    .append(write(call.path("arguments"))).append(": ")
                    .append(call.path("reason").asText().equals("outcome_unknown")
                            ? "it was interrupted, and may have taken effect"
                            : "it needs approval")
                    .append('\n');
        }
        return text.append(acceptsDecisions && canDecide
                ? "Show them to the user and ask what to do. Don't decide yourself. Then call "
                        + CONTINUE + " with this run ID and the decisions."
                : "They can't be decided here. Tell the user. Once someone who may has decided,"
                        + " call " + CONTINUE + " with this run ID to see the result.").toString();
    }

    /** Gives each rejection a reason, because the agent is told one. */
    private static ArrayNode checked(JsonNode decisions) {
        ArrayNode checked = JSON.createArrayNode();
        for (JsonNode decision : decisions) {
            if (!(decision instanceof ObjectNode object)) {
                throw ApiException.badRequest("Each decision has a callId and an outcome");
            }
            ObjectNode copy = object.deepCopy();
            if (copy.path("outcome").asText().equals("reject") && !copy.hasNonNull("reason")) {
                copy.put("reason", "Rejected");
            }
            checked.add(copy);
        }
        return checked;
    }

    private static String runId(JsonNode arguments) {
        JsonNode id = arguments.path("runId");
        if (!id.isTextual()) {
            throw ApiException.badRequest("runId is the ID of a run, as a string");
        }
        return id.asText();
    }

    private static String key(Map<String, Object> meta) {
        Object key = meta == null ? null : meta.get(IDEMPOTENCY_KEY);
        if (key == null) {
            return null;
        }
        if (!(key instanceof String text) || text.isBlank() || text.length() > 255) {
            throw ApiException.badRequest(IDEMPOTENCY_KEY + " is a string of 1 to 255 characters");
        }
        return text;
    }

    private void add(ToolDefinition tool) {
        definitions.put(tool.name(), tool);
    }

    private static Map<String, Object> object(List<String> properties) {
        return map("{\"type\": \"object\", \"properties\": {"
                + String.join(",", properties)
                + "}, \"required\": [\"runId\"], \"additionalProperties\": false}");
    }

    private static Map<String, Object> map(String json) {
        try {
            return JSON.readValue(json, MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String write(JsonNode json) {
        return json.isMissingNode() ? "No output was recorded." : json.toString();
    }
}
