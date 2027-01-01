// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Prints a run record as text that a developer can read from top to bottom. */
public final class RunTimeline {

    private static final int MAX_VALUE_LENGTH = 200;

    private final JsonNode record;
    private final Instant start;
    /** Short numbers for operations, whose IDs are long. */
    private final Map<String, Integer> numbers = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    private RunTimeline(RunRecord record) {
        this.record = record.json();
        this.start = Instant.parse(this.record.path("run").path("startedAt").asText());
    }

    public static String render(RunRecord record) {
        RunTimeline timeline = new RunTimeline(record);
        timeline.writeRun();
        record.json().path("operations").forEach(timeline::writeOperation);
        timeline.writeOutcome();
        return timeline.out.toString();
    }

    private void writeRun() {
        JsonNode run = record.path("run");
        String by = run.has("graph")
                ? "graph " + text(run.path("graph"), "name")
                : text(run.path("agent"), "name");
        line("Run %s by %s: %s%s, %s%s", text(run, "id"), by,
                text(run, "status"), duration(run), usage(run.path("usage")),
                run.has("cost") ? ", " + cost(run.path("cost")) : "");
        if (run.has("conversationId")) {
            detail("turn of", "conversation " + text(run, "conversationId")
                    + (run.has("previousRunId")
                            ? ", after run " + text(run, "previousRunId") : ""));
        }
        if (run.has("input")) {
            detail("input", value(run.path("input")));
        }
        for (JsonNode skill : run.path("skills")) {
            if (!skill.has("loadedBy")) {
                detail("skill", text(skill, "name") + ", loaded in an earlier turn");
            }
        }
        for (JsonNode selection : run.path("toolSelections")) {
            if (!selection.has("foundBy")) {
                detail("chosen", "at +" + seconds(start, text(selection, "at")) + " tools "
                        + names(selection));
            }
        }
        for (JsonNode segment : run.path("segments")) {
            detail("segment", "at +" + seconds(start, text(segment, "startedAt")) + " because of "
                    + text(segment, "reason").replace('_', ' ')
                    + (segment.has("summary") ? ": " + value(segment.path("summary")) : ""));
        }
    }

    private void writeOperation(JsonNode operation) {
        int number = numbers.size() + 1;
        numbers.put(text(operation, "id"), number);
        String title = switch (text(operation, "type")) {
            case "model_call" -> "model " + text(operation, "provider")
                    + "/" + text(operation, "model")
                    + (operation.has("purpose") ? " for a " + text(operation, "purpose") : "");
            case "tool_call" -> "tool " + text(operation, "tool");
            case "step" -> "step " + text(operation, "node");
            default -> text(operation, "type");
        };
        line("%n#%d +%s %s: %s%s%s", number, seconds(start, text(operation, "startedAt")), title,
                text(operation, "status"), duration(operation), causes(operation));
        switch (text(operation, "type")) {
            case "model_call" -> writeModelCall(operation);
            case "tool_call" -> writeToolCall(operation);
            case "step" -> writeStep(operation);
            default -> { }
        }
    }

    private void writeStep(JsonNode step) {
        JsonNode decision = step.path("decision");
        if (decision.has("originalInput")) {
            detail("asked", value(decision.path("originalInput")));
        }
        detail("input", value(step.path("input")));
        writeDecisionReason(step);
        if (!decision.isMissingNode()) {
            writeDecision(decision);
        }
        if (step.has("childRunId")) {
            detail("run", text(step, "childRunId")
                    + (text(step, "status").equals("awaiting_decision")
                            ? ", which waits for a decision"
                            : ""));
        }
        if (step.has("output")) {
            detail("output", value(step.path("output")));
        }
        if (step.has("route")) {
            List<String> targets = new ArrayList<>();
            step.path("route").path("targets").forEach(target -> targets.add(target.asText()));
            detail("routed", "to " + text(step, "next") + " from the output, of "
                    + String.join(", ", targets));
        } else if (step.has("next")) {
            detail("next", text(step, "next"));
        }
        if (step.has("error")) {
            detail("error", value(step.path("error")));
        }
    }

    private void writeModelCall(JsonNode call) {
        JsonNode request = call.path("request");
        boolean summary = text(call, "purpose").equals("summary");
        int first = request.path("firstMessage").asInt();
        detail("sent", summary
                ? "the older part of the conversation"
                : request.path("messageCount").asInt() - first + " messages"
                + (first > 0 ? " of a new segment" : "")
                + (request.has("earlierMessageCount")
                        ? ", after " + request.path("earlierMessageCount").asInt()
                                + " from earlier turns"
                        : ""));
        for (JsonNode addition : record.path("conversation").path("toolAdditions")) {
            if (!summary && addition.path("afterMessage").asInt()
                    == request.path("messageCount").asInt()) {
                List<String> added = new ArrayList<>();
                addition.path("tools").forEach(tool -> added.add(text(tool, "name")));
                detail("added", "tools " + String.join(", ", added));
            }
        }
        writeContext(request.path("context"));
        int number = 0;
        for (JsonNode attempt : call.path("attempts")) {
            number++;
            if (attempt.has("model")) {
                detail("attempt " + number, "sent to fallback "
                        + text(attempt, "provider") + "/" + text(attempt, "model"));
            }
            if (attempt.has("changedRequest") && !summary) {
                detail("attempt " + number, "an interceptor changed the request");
            }
            if (attempt.has("error")) {
                detail("attempt " + number, "failed: " + value(attempt.path("error")));
            }
        }
        for (JsonNode fallback : call.path("fallbacks")) {
            detail("fell back", "from " + model(fallback.path("from")) + " to "
                    + model(fallback.path("to")) + ": " + value(fallback.path("reason")));
        }
        if (!call.has("responseMessage")) {
            return;
        }
        detail("stopped", text(call, "stopReason") + ", " + usage(call.path("usage")));
        if (call.has("cost")) {
            JsonNode cost = call.path("cost");
            detail("cost", cost(cost) + " at " + decimal(cost.path("inputPerMillionTokens"))
                    + " in" + cachePrices(cost)
                    + " and " + decimal(cost.path("outputPerMillionTokens"))
                    + " out per million tokens");
        }
        JsonNode message = record.path("conversation").path("messages")
                .path(call.path("responseMessage").asInt());
        for (JsonNode part : message.path("parts")) {
            switch (text(part, "type")) {
                case "text" -> detail("said", value(part.path("text")));
                case "reasoning" -> detail("reasoning", value(part.path("text")));
                case "tool_call" -> detail("asked for",
                        text(part, "name") + " " + value(part.path("arguments")));
                default -> { }
            }
        }
    }

    private void writeContext(JsonNode context) {
        if (context.isMissingNode()) {
            return;
        }
        List<String> sections = new ArrayList<>();
        context.path("sections").forEach(section ->
                sections.add(text(section, "name") + " " + text(section, "tokens")));
        detail("context", text(context, "tokens")
                + (context.has("budget") ? " of " + text(context, "budget") : "") + " tokens, "
                + (context.path("counted").asBoolean() ? "counted" : "estimated") + ": "
                + String.join(", ", sections));
        for (JsonNode result : context.path("shortened")) {
            detail("shortened", text(result, "tool") + " from " + text(result, "size") + " to "
                    + text(result, "sentSize") + " bytes"
                    + (result.has("contentId") ? ", saved as " + text(result, "contentId") : ""));
        }
    }

    private void writeToolCall(JsonNode call) {
        JsonNode decision = call.path("decision");
        if (decision.has("originalArguments")) {
            detail("asked", value(decision.path("originalArguments")));
        }
        detail("arguments", value(call.path("arguments")));
        writeDecisionReason(call);
        if (!decision.isMissingNode()) {
            writeDecision(decision);
        }
        if (call.has("childRunId")) {
            detail("run", text(call, "childRunId")
                    + (text(call, "status").equals("awaiting_decision")
                            ? ", which waits for a decision"
                            : ""));
        }
        if (call.has("result")) {
            detail("result", value(call.path("result")));
        }
        for (JsonNode skill : record.path("run").path("skills")) {
            if (text(skill, "loadedBy").equals(text(call, "id"))) {
                detail("loaded", "skill " + text(skill, "name") + " "
                        + text(skill, "contentHash"));
            }
        }
        for (JsonNode selection : record.path("run").path("toolSelections")) {
            if (text(selection, "foundBy").equals(text(call, "id"))) {
                detail("found", "tools " + names(selection));
            }
        }
        if (call.has("resultContent")) {
            JsonNode content = call.path("resultContent");
            detail("saved", text(content, "size") + " bytes as " + text(content, "id"));
        }
        for (JsonNode source : call.path("sources")) {
            detail("source", text(source, "title") + " " + text(source, "uri"));
        }
    }

    private static String names(JsonNode selection) {
        return String.join(", ", selection.path("tools").valueStream()
                .map(JsonNode::asText).toList());
    }

    /** Says why a call waits, or waited, for a person. */
    private void writeDecisionReason(JsonNode operation) {
        if (text(operation, "decisionReason").equals("outcome_unknown")) {
            detail("unknown", "the run stopped while this ran, so its outcome is unknown");
        }
    }

    private void writeDecision(JsonNode decision) {
        String reason = decision.has("reason") ? ": " + value(decision.path("reason")) : "";
        detail("decision", text(decision, "outcome").replace('_', ' ') + " by "
                + text(decision, "decidedBy") + " at +"
                + seconds(start, text(decision, "decidedAt")) + reason);
    }

    private void writeOutcome() {
        JsonNode run = record.path("run");
        JsonNode limit = run.path("limit");
        out.append(System.lineSeparator());
        if (run.has("output")) {
            line(run.has("graph") ? "Final state: %s" : "Answer: %s", value(run.path("output")));
        }
        if (run.has("error")) {
            line("Error: %s", value(run.path("error")));
        }
        if (text(run, "status").equals("awaiting_decision")) {
            List<String> waiting = new ArrayList<>();
            record.path("operations").forEach(operation -> {
                if (text(operation, "status").equals("awaiting_decision")) {
                    waiting.add("#" + numbers.get(text(operation, "id")));
                }
            });
            line("Waiting for a decision about %s", String.join(" and ", waiting));
        }
        if (run.has("traceIds")) {
            List<String> traces = new ArrayList<>();
            run.path("traceIds").forEach(trace -> traces.add(trace.asText()));
            line("Traces: %s", String.join(", ", traces));
        }
        if (!limit.isMissingNode()) {
            line("Limit reached: %s, used %s of %s",
                    text(limit, "name"), text(limit, "used"), text(limit, "allowed"));
            writeContext(run.path("context"));
        }
    }

    private String causes(JsonNode operation) {
        List<String> causes = new ArrayList<>();
        for (JsonNode cause : operation.path("causedBy")) {
            causes.add("#" + numbers.get(cause.asText()));
        }
        return causes.isEmpty() ? "" : ", after " + String.join(" and ", causes);
    }

    private static String value(JsonNode captured) {
        if (!text(captured, "state").equals("recorded")) {
            return "[" + text(captured, "state") + ": " + text(captured, "reason") + "]";
        }
        JsonNode value = captured.path("value");
        String shown = value.isTextual() ? value.textValue() : value.toString();
        return shown.length() <= MAX_VALUE_LENGTH
                ? shown
                : shown.substring(0, MAX_VALUE_LENGTH) + "... (" + shown.length() + " characters)";
    }

    private static String model(JsonNode model) {
        return text(model, "provider") + "/" + text(model, "model");
    }

    private static String cost(JsonNode cost) {
        return decimal(cost.path("amount")) + " " + text(cost, "currency");
    }

    private static String decimal(JsonNode number) {
        return number.decimalValue().toPlainString();
    }

    private static String usage(JsonNode usage) {
        List<String> cached = new ArrayList<>();
        if (usage.has("cacheReadInputTokens")) {
            cached.add(text(usage, "cacheReadInputTokens") + " read from cache");
        }
        if (usage.has("cacheWriteInputTokens")) {
            cached.add(text(usage, "cacheWriteInputTokens") + " written to cache");
        }
        return text(usage, "inputTokens") + " tokens in"
                + (cached.isEmpty() ? "" : " (" + String.join(", ", cached) + ")")
                + ", " + text(usage, "outputTokens") + " out";
    }

    private static String cachePrices(JsonNode cost) {
        String prices = "";
        if (cost.has("cacheReadPerMillionTokens")) {
            prices += ", " + decimal(cost.path("cacheReadPerMillionTokens")) + " cache read";
        }
        if (cost.has("cacheWritePerMillionTokens")) {
            prices += ", " + decimal(cost.path("cacheWritePerMillionTokens")) + " cache write";
        }
        return prices;
    }

    /** Returns how long something took, or nothing if it hasn't ended. */
    private static String duration(JsonNode node) {
        return node.has("endedAt")
                ? " in " + seconds(Instant.parse(text(node, "startedAt")), text(node, "endedAt"))
                : "";
    }

    private static String seconds(Instant from, String to) {
        long millis = Duration.between(from, Instant.parse(to)).toMillis();
        return String.format(Locale.ROOT, "%.3fs", millis / 1000.0);
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText();
    }

    private void detail(String name, String value) {
        line("    %-10s %s", name, value.replace("\n", "\n" + " ".repeat(15)));
    }

    private void line(String format, Object... values) {
        out.append(String.format(Locale.ROOT, format, values)).append(System.lineSeparator());
    }
}
