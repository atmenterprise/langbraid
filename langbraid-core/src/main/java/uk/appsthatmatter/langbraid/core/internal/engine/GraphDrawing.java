// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import uk.appsthatmatter.langbraid.core.internal.json.Json;

/** Describes a graph's definition as JSON or Mermaid, optionally with one of its runs on top. */
public final class GraphDrawing {

    static final String FORMAT = "langbraid.graph";
    static final String VERSION = "0.1-draft";

    private static final String END = GraphDefinition.END;

    private GraphDrawing() {}

    /** In the format of {@code spec/graph.schema.json}. */
    public static String toJson(GraphDefinition<?> graph) {
        return Json.write(json(graph));
    }

    private static <S extends Record> ObjectNode json(GraphDefinition<S> graph) {
        ObjectNode json = Json.object()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("name", graph.name())
                .put("start", graph.start());
        if (graph.maxSteps() > 0) {
            json.put("maxSteps", graph.maxSteps());
        }
        ArrayNode nodes = json.putArray("nodes");
        for (GraphNode<S> node : graph.nodes().values()) {
            ObjectNode item = nodes.addObject()
                    .put("name", node.name())
                    .put("kind", kind(node))
                    .put("effect", node.effect().name().toLowerCase(Locale.ROOT));
            switch (node) {
                case GraphNode.AgentCall<S, ?> call -> item.put("agent", call.agent().name());
                case GraphNode.Parallel<S> parallel -> {
                    ArrayNode branches = item.putArray("branches");
                    parallel.branches().forEach(branches::add);
                }
                case GraphNode.Step<S> step -> { }
            }
            if (graph.requiresApproval(node.name())) {
                item.put("approvalRequired", true);
            }
        }
        ArrayNode edges = json.putArray("edges");
        for (Link link : links(graph)) {
            edges.addObject().put("from", link.from()).put("to", link.to()).put("kind", link.kind());
        }
        return json;
    }

    /** A flowchart that GitHub, GitLab and most Markdown viewers can draw. */
    public static String toMermaid(GraphDefinition<?> graph) {
        return mermaid(graph, null);
    }

    /**
     * The flowchart, showing how often a run visited each node, how the latest visit ended and
     * which edges it took.
     *
     * @param record a run record of this graph, as JSON
     */
    public static String toMermaid(GraphDefinition<?> graph, JsonNode record) {
        return mermaid(graph, record);
    }

    private static <S extends Record> String mermaid(GraphDefinition<S> graph, JsonNode record) {
        Visits visits = record == null ? null : Visits.of(record);
        Map<String, String> ids = new HashMap<>();
        StringBuilder out = new StringBuilder("flowchart TD\n");
        out.append("    start((start))\n");
        out.append("    finish((end))\n");
        for (GraphNode<S> node : graph.nodes().values()) {
            String id = "n" + (ids.size() + 1);
            ids.put(node.name(), id);
            StringBuilder text = new StringBuilder(node.name());
            if (node instanceof GraphNode.AgentCall<S, ?> call) {
                text.append("\nagent ").append(call.agent().name());
            }
            if (graph.requiresApproval(node.name())) {
                text.append("\nneeds approval");
            }
            if (visits != null && visits.count(node.name()) > 0) {
                text.append('\n').append(visits.count(node.name())).append("× ")
                        .append(visits.status(node.name()).replace('_', ' '));
            }
            String label = escape(text.toString());
            out.append("    ").append(id).append(switch (node) {
                case GraphNode.Step<S> step -> "[\"" + label + "\"]";
                case GraphNode.AgentCall<S, ?> call -> "([\"" + label + "\"])";
                case GraphNode.Parallel<S> parallel -> "{{\"" + label + "\"}}";
            }).append('\n');
            if (visits != null) {
                out.append("    class ").append(id).append(' ')
                        .append(visits.styleOf(node.name())).append('\n');
            }
        }
        List<Link> links = new ArrayList<>();
        links.add(new Link("", graph.start(), "edge"));
        links.addAll(links(graph));
        List<Integer> taken = new ArrayList<>();
        for (int i = 0; i < links.size(); i++) {
            Link link = links.get(i);
            String from = link.from().isEmpty() ? "start" : ids.get(link.from());
            String to = link.to().equals(END) ? "finish" : ids.get(link.to());
            String arrow = switch (link.kind()) {
                case "route" -> " -.-> ";
                case "branch" -> " ==> ";
                default -> " --> ";
            };
            out.append("    ").append(from).append(arrow).append(to).append('\n');
            if (visits != null && visits.took(link)) {
                taken.add(i);
            }
        }
        if (visits != null) {
            out.append("    classDef done stroke:#2e7d32,stroke-width:2px\n");
            out.append("    classDef problem stroke:#c62828,stroke-width:2px\n");
            out.append("    classDef waiting stroke:#ef6c00,stroke-width:2px,stroke-dasharray:4 3\n");
            out.append("    classDef running stroke-dasharray:4 3\n");
            out.append("    classDef unvisited opacity:0.5\n");
            if (!taken.isEmpty()) {
                StringJoiner indexes = new StringJoiner(",");
                taken.forEach(index -> indexes.add(String.valueOf(index)));
                out.append("    linkStyle ").append(indexes)
                        .append(" stroke:#2e7d32,stroke-width:3px\n");
            }
        }
        return out.toString();
    }

    /** Every edge, route target and branch, in the order of the nodes. */
    private static <S extends Record> List<Link> links(GraphDefinition<S> graph) {
        List<Link> links = new ArrayList<>();
        for (GraphNode<S> node : graph.nodes().values()) {
            if (node instanceof GraphNode.Parallel<S> parallel) {
                parallel.branches().forEach(
                        branch -> links.add(new Link(node.name(), branch, "branch")));
            }
            GraphExit<S> exit = graph.exit(node.name());
            String kind = exit instanceof GraphExit.Route<S> ? "route" : "edge";
            exit.targets().forEach(target -> links.add(new Link(node.name(), target, kind)));
        }
        return links;
    }

    private static String kind(GraphNode<?> node) {
        return switch (node) {
            case GraphNode.Step<?> step -> "step";
            case GraphNode.AgentCall<?, ?> call -> "agent";
            case GraphNode.Parallel<?> parallel -> "parallel";
        };
    }

    /** Mermaid labels can't contain quotes, and use HTML line breaks. */
    private static String escape(String text) {
        return text.replace("\"", "#quot;").replace("\n", "<br>");
    }

    private record Link(String from, String to, String kind) {}

    /** What a run record says about each node. */
    private static final class Visits {

        private final Map<String, Integer> counts = new HashMap<>();
        private final Map<String, String> latest = new HashMap<>();
        private final Set<String> taken = new HashSet<>();

        static Visits of(JsonNode record) {
            Visits visits = new Visits();
            boolean any = false;
            for (JsonNode operation : record.path("operations")) {
                if (!operation.path("type").asText().equals("step")) {
                    continue;
                }
                any = true;
                String node = operation.path("node").asText();
                visits.counts.merge(node, 1, Integer::sum);
                visits.latest.put(node, operation.path("status").asText());
                if (operation.has("next")) {
                    visits.taken.add(node + ">" + operation.path("next").asText());
                }
                String path = operation.path("path").asText();
                int branch = path.lastIndexOf('/');
                if (branch > 0 && path.substring(branch + 1).startsWith("0:")) {
                    // The first visit of a branch was reached from its parallel node.
                    String parallel = path.substring(0, path.lastIndexOf('/', branch - 1));
                    String parallelNode = parallel.substring(parallel.lastIndexOf(':') + 1);
                    visits.taken.add(parallelNode + ">" + node);
                }
            }
            if (any) {
                visits.taken.add(">" + firstNode(record));
            }
            return visits;
        }

        private static String firstNode(JsonNode record) {
            for (JsonNode operation : record.path("operations")) {
                if (operation.path("path").asText().startsWith("0:")) {
                    return operation.path("node").asText();
                }
            }
            return "";
        }

        int count(String node) {
            return counts.getOrDefault(node, 0);
        }

        String status(String node) {
            return latest.get(node);
        }

        String styleOf(String node) {
            String status = latest.get(node);
            if (status == null) {
                return "unvisited";
            }
            return switch (status) {
                case "succeeded" -> "done";
                case "running" -> "running";
                case "awaiting_decision" -> "waiting";
                default -> "problem";
            };
        }

        boolean took(Link link) {
            return taken.contains(link.from() + ">" + link.to());
        }
    }
}
