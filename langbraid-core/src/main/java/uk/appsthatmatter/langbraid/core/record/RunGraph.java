// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/**
 * Shows a run's calls and what led to each, as JSON in the format of
 * {@code spec/run-graph.schema.json} or as a Mermaid flowchart. Built only from the run record.
 *
 * <pre>{@code
 * String mermaid = RunGraph.of(agent.runRecord(runId)).toMermaid();
 * }</pre>
 */
public final class RunGraph {

    static final String FORMAT = "langbraid.run-graph";
    static final String VERSION = "0.1-draft";

    /**
     * @param label the model for a model call, the tool for a tool call, or the node for a
     *     graph step
     * @param fellBackFrom the models a model call left, as {@code provider/model}, in order
     * @param cost what a model call cost, or null if it has no price
     * @param currency the currency of the cost, or null
     * @param next for a step, the node the graph went to next, or null
     * @param routeTargets for a step whose route chose {@code next}, every target it could
     *     have chosen, otherwise empty
     */
    public record Node(
            String id,
            String type,
            String label,
            String status,
            String childRunId,
            List<String> fellBackFrom,
            BigDecimal cost,
            String currency,
            String next,
            List<String> routeTargets) {

        public Node {
            fellBackFrom = List.copyOf(fellBackFrom);
            routeTargets = List.copyOf(routeTargets);
        }

        public Node(String id, String type, String label, String status, String childRunId) {
            this(id, type, label, status, childRunId, List.of(), null, null, null, List.of());
        }
    }

    public record Edge(String from, String to) {}

    private final String runId;
    private final List<Node> nodes;
    private final List<Edge> edges;

    private RunGraph(String runId, List<Node> nodes, List<Edge> edges) {
        this.runId = runId;
        this.nodes = List.copyOf(nodes);
        this.edges = List.copyOf(edges);
    }

    public static RunGraph of(RunRecord record) {
        JsonNode json = record.json();
        List<Node> nodes = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        for (JsonNode operation : json.path("operations")) {
            String id = operation.path("id").asText();
            String type = operation.path("type").asText();
            String label = switch (type) {
                case "model_call" -> operation.path("model").asText();
                case "tool_call" -> operation.path("tool").asText();
                case "step" -> operation.path("node").asText();
                default -> type;
            };
            JsonNode child = operation.path("childRunId");
            List<String> fellBackFrom = new ArrayList<>();
            for (JsonNode fallback : operation.path("fallbacks")) {
                fellBackFrom.add(fallback.path("from").path("provider").asText() + "/"
                        + fallback.path("from").path("model").asText());
            }
            JsonNode cost = operation.path("cost");
            List<String> routeTargets = new ArrayList<>();
            operation.path("route").path("targets").forEach(t -> routeTargets.add(t.asText()));
            JsonNode next = operation.path("next");
            nodes.add(new Node(id, type, label, operation.path("status").asText(),
                    child.isMissingNode() ? null : child.asText(), fellBackFrom,
                    cost.isMissingNode() ? null : cost.path("amount").decimalValue(),
                    cost.isMissingNode() ? null : cost.path("currency").asText(),
                    next.isMissingNode() ? null : next.asText(), routeTargets));
            for (JsonNode cause : operation.path("causedBy")) {
                edges.add(new Edge(cause.asText(), id));
            }
        }
        return new RunGraph(json.path("run").path("id").asText(), nodes, edges);
    }

    public String runId() {
        return runId;
    }

    /** In the order the calls started. */
    public List<Node> nodes() {
        return nodes;
    }

    public List<Edge> edges() {
        return edges;
    }

    public String toJson() {
        ObjectNode json = Json.object()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("runId", runId);
        ArrayNode nodeArray = json.putArray("nodes");
        for (Node node : nodes) {
            ObjectNode item = nodeArray.addObject()
                    .put("id", node.id())
                    .put("type", node.type())
                    .put("label", node.label())
                    .put("status", node.status());
            if (node.childRunId() != null) {
                item.put("childRunId", node.childRunId());
            }
            if (!node.fellBackFrom().isEmpty()) {
                node.fellBackFrom().forEach(item.putArray("fellBackFrom")::add);
            }
            if (node.next() != null) {
                item.put("next", node.next());
            }
            if (!node.routeTargets().isEmpty()) {
                node.routeTargets().forEach(item.putArray("routeTargets")::add);
            }
            if (node.cost() != null) {
                item.putObject("cost")
                        .put("amount", node.cost())
                        .put("currency", node.currency());
            }
        }
        ArrayNode edgeArray = json.putArray("edges");
        edges.forEach(edge -> edgeArray.addObject().put("from", edge.from()).put("to", edge.to()));
        return Json.write(json);
    }

    /** A flowchart that GitHub, GitLab and most Markdown viewers can draw. */
    public String toMermaid() {
        Map<String, String> names = new HashMap<>();
        StringBuilder out = new StringBuilder("flowchart TD\n");
        for (Node node : nodes) {
            String name = "n" + (names.size() + 1);
            names.put(node.id(), name);
            StringBuilder label = new StringBuilder(node.label())
                    .append('\n').append(node.status().replace('_', ' '));
            if (!node.fellBackFrom().isEmpty()) {
                label.append("\nafter ").append(String.join(", ", node.fellBackFrom()))
                        .append(" failed");
            }
            if (!node.routeTargets().isEmpty()) {
                label.append("\nrouted to ").append(node.next());
            }
            if (node.cost() != null) {
                label.append('\n').append(node.cost().toPlainString())
                        .append(' ').append(node.currency());
            }
            String text = escape(label.toString());
            String shape = switch (node.type()) {
                case "tool_call" -> "[[\"" + text + "\"]]";
                case "step" -> "[\"" + text + "\"]";
                default -> "([\"" + text + "\"])";
            };
            out.append("    ").append(name).append(shape).append('\n');
            if (!node.status().equals("succeeded")) {
                out.append("    class ").append(name).append(' ')
                        .append(node.status().equals("running") ? "running" : "problem")
                        .append('\n');
            }
        }
        for (Edge edge : edges) {
            out.append("    ").append(names.get(edge.from())).append(" --> ")
                    .append(names.get(edge.to())).append('\n');
        }
        out.append("    classDef problem stroke:#c62828,stroke-width:2px\n");
        out.append("    classDef running stroke-dasharray:4 3\n");
        return out.toString();
    }

    /** Mermaid labels can't contain quotes, and use HTML line breaks. */
    private static String escape(String text) {
        return text.replace("\"", "#quot;").replace("\n", "<br>");
    }
}
