// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Builds a run record from journal events, in order. */
final class RunRecordWriter {

    private static final String STATUS = "status";
    private static final String ENDED_AT = "endedAt";
    private static final String RUNNING = "running";
    private static final String FAILED = "failed";
    private static final String CANCELLED = "cancelled";
    private static final String AWAITING_DECISION = "awaiting_decision";
    private static final String DECISION = "decision";
    private static final String ARGUMENTS = "arguments";
    private static final String INPUT = "input";
    private static final String STEP = "step";
    private static final String EARLIER_MESSAGES = "earlierMessageCount";

    private final ValueCapture values;
    private final ConversationWriter conversations;
    private final ResultTools resultTools = new ResultTools();
    /** The latest arguments of each call to {@code read_result}, by call ID. */
    private final Map<String, String> readArguments = new HashMap<>();
    private final ObjectNode run = Json.object();
    private final Map<String, ObjectNode> operations = new LinkedHashMap<>();
    private final List<Message> messages = new ArrayList<>();
    private JournalEvent.RunStarted started;
    /** Steps marked as waiting because an agent they ran is waiting. */
    private final Set<String> waitingInside = new HashSet<>();
    /** The agent's definition after a resume that changed it, or null. */
    private JournalEvent.Definition changedTo;
    private Usage usage = Usage.NONE;
    private JournalEvent.RunCost cost;
    /** The model that a call's next attempt goes to, after a fallback, by call ID. */
    private final Map<String, JournalEvent.ModelFallback> fallingBack = new HashMap<>();
    /** What each call that summarises the conversation sends, by call ID. */
    private final Map<String, JournalEvent.Summarising> summarising = new HashMap<>();
    /** The tools whose content the summary that a call sends can repeat, by call ID. */
    private final Map<String, Set<String>> summaryTools = new HashMap<>();
    /** The answers of those calls, by call ID. */
    private final Map<String, Message> summaries = new LinkedHashMap<>();
    /** The position of the first message that is still sent. */
    private int firstMessage;
    /** The added tools that are sent from the start of the current segment. */
    private List<ToolSpec> firstTools = List.of();
    /** The tools that were added later, by their position in {@link #messages}. */
    private final List<ToolAddition> laterTools = new ArrayList<>();

    RunRecordWriter(RunId id, ValueCapture values) {
        this.values = values;
        this.conversations = new ConversationWriter(values, resultTools);
        run.put("id", id.value());
    }

    void add(Instant at, JournalEvent event) {
        switch (event) {
            case JournalEvent.RunStarted e -> startRun(at, e);
            case JournalEvent.MessageAdded e -> messages.add(e.message());
            case JournalEvent.SegmentStarted e -> startSegment(at, e);
            case JournalEvent.ModelCallStarted e -> startModelCall(at, e);
            case JournalEvent.ContextAssembled e -> addContext(e);
            case JournalEvent.ModelAttemptStarted e -> startAttempt(at, e);
            case JournalEvent.ModelAttemptFailed e -> failAttempt(at, e);
            case JournalEvent.ModelFallback e -> fallBack(at, e);
            case JournalEvent.ModelCallFinished e -> finishModelCall(at, e);
            case JournalEvent.ToolRequested e -> requestTool(at, e);
            case JournalEvent.ToolStarted e -> startTool(e);
            case JournalEvent.AgentCalled e ->
                    operation(e.callId()).put("childRunId", e.childRunId());
            case JournalEvent.ToolFinished e -> finishTool(at, e);
            case JournalEvent.SkillLoaded e -> addSkill(e.skill(), e.callId());
            case JournalEvent.ToolsAdded e -> addTools(e);
            case JournalEvent.ToolsSelected e -> selectTools(at, e);
            case JournalEvent.RunFinished e -> finishRun(at, e);
            case JournalEvent.DecisionRequested e -> operation(e.callId())
                    .put(STATUS, AWAITING_DECISION)
                    .put("decisionReason", ConversationWriter.lowerCase(e.reason()));
            case JournalEvent.RunPaused e -> pauseRun(e);
            case JournalEvent.RunResumed e -> resumeRun(at, e);
            case JournalEvent.DecisionMade e -> decide(at, e);
            case JournalEvent.GraphStarted e -> startGraph(at, e);
            case JournalEvent.StepRequested e -> requestStep(at, e);
            case JournalEvent.StepStarted e -> operation(e.callId()).put(STATUS, RUNNING)
                    .set(INPUT, state(operation(e.callId()), e.stateJson()));
            case JournalEvent.StepFinished e -> finishStep(at, e);
            case JournalEvent.StepFailed e -> failStep(at, e);
            case JournalEvent.TraceRecorded e -> {
                if (!run.has("traceIds")) {
                    run.putArray("traceIds");
                }
                ((ArrayNode) run.get("traceIds")).add(e.traceId());
            }
        }
    }

    RunRecord finish() {
        run.set("usage", usage(usage));
        if (cost != null) {
            run.set("cost", Json.object()
                    .put("currency", cost.currency())
                    .put("amount", cost.amount()));
        }
        // No call sent them as they are, so they come after everything that was sent.
        List<Message> all = new ArrayList<>(messages);
        summaries.forEach((callId, message) -> {
            operation(callId).put("responseMessage", all.size());
            all.add(message);
        });
        ObjectNode record = Json.object()
                .put("format", RunRecord.FORMAT)
                .put("version", RunRecord.VERSION);
        record.set("run", run);
        ObjectNode conversation = started == null
                // A graph has no conversation of its own. Its agents' runs have theirs.
                ? conversations.write("", List.of(), List.of())
                : conversations.write(started.instructions(),
                        with(started.tools(), started.added()), all);
        ConversationWriter.addTools(conversation, laterTools);
        record.set("conversation", conversation);
        record.putArray("operations").addAll(operations.values());
        return new RunRecord(record);
    }

    private void startRun(Instant at, JournalEvent.RunStarted e) {
        started = e;
        resultTools.offered(e.tools());
        startWith(e.added());
        messages.add(e.input());
        if (e.parentRunId() != null) {
            run.put("parentRunId", e.parentRunId()).put("parentOperationId", e.parentCallId());
        }
        identify(e.user(), e.tenant());
        if (e.conversationId() != null) {
            run.put("conversationId", e.conversationId());
        }
        if (e.previousRunId() != null) {
            run.put("previousRunId", e.previousRunId());
        }
        run.putObject("agent").put("name", e.agentName()).put("fingerprint", e.fingerprint());
        run.put(STATUS, RUNNING).put("startedAt", at.toString());
    }

    /** What earlier turns or an earlier segment added. */
    private void startWith(JournalEvent.Added added) {
        firstTools = added == null ? List.of() : added.tools();
        resultTools.offered(firstTools);
        if (added != null) {
            if (added.earlierTools() != null) {
                // Their saved results can be read in this run.
                added.earlierTools().forEach(resultTools::offered);
            }
            added.skills().forEach(skill -> addSkill(skill, null));
        }
    }

    private static List<ToolSpec> with(List<ToolSpec> tools, JournalEvent.Added added) {
        List<ToolSpec> all = new ArrayList<>(tools);
        if (added != null) {
            all.addAll(added.tools());
        }
        return all;
    }

    /** @param callId the call that loaded it, or null if an earlier turn did */
    private void addSkill(JournalEvent.LoadedSkill skill, String callId) {
        for (JsonNode known : run.path("skills")) {
            if (known.path("name").asText().equals(skill.name())
                    && known.path("contentHash").asText().equals(skill.contentHash())) {
                return;
            }
        }
        if (!run.has("skills")) {
            run.putArray("skills");
        }
        ObjectNode json = ((ArrayNode) run.get("skills")).addObject()
                .put("name", skill.name())
                .put("contentHash", skill.contentHash());
        if (callId != null) {
            json.put("loadedBy", callId);
        }
    }

    private void addTools(JournalEvent.ToolsAdded e) {
        resultTools.offered(e.tools());
        laterTools.add(new ToolAddition(firstMessage + e.afterMessage(), e.tools()));
    }

    private void selectTools(Instant at, JournalEvent.ToolsSelected e) {
        if (e.tools().isEmpty()) {
            return;
        }
        if (!run.has("toolSelections")) {
            run.putArray("toolSelections");
        }
        ObjectNode selection = ((ArrayNode) run.get("toolSelections")).addObject()
                .put("at", at.toString());
        if (e.callId() != null) {
            selection.put("foundBy", e.callId());
        }
        selection.set("tools", Json.toNode(e.tools()));
    }

    private void startGraph(Instant at, JournalEvent.GraphStarted e) {
        if (e.parentRunId() != null) {
            run.put("parentRunId", e.parentRunId()).put("parentOperationId", e.parentCallId());
        }
        identify(e.user(), e.tenant());
        // Readers of agent runs find the graph's name and fingerprint where they expect them.
        run.putObject("agent").put("name", e.graphName()).put("fingerprint", e.fingerprint());
        run.putObject("graph").put("name", e.graphName());
        run.set(INPUT, values.json(Redaction.Field.STATE, null, e.stateJson()));
        run.put(STATUS, RUNNING).put("startedAt", at.toString());
    }

    private void identify(String user, String tenant) {
        if (user != null) {
            run.put("user", user);
        }
        if (tenant != null) {
            run.put("tenant", tenant);
        }
    }

    private void requestStep(Instant at, JournalEvent.StepRequested e) {
        ObjectNode step = startOperation(at, e.callId(), STEP, e.causedBy())
                .put("node", e.node())
                .put("path", e.path())
                .put("effect", ConversationWriter.lowerCase(e.effect()));
        step.set(INPUT, state(step, e.stateJson()));
    }

    private void finishStep(Instant at, JournalEvent.StepFinished e) {
        ObjectNode step = operation(e.callId());
        boolean rejected = step.path(DECISION).path("outcome").asText().equals("rejected");
        step.put(STATUS, rejected ? "rejected" : "succeeded")
                .put(ENDED_AT, at.toString())
                .put("next", e.next());
        step.set("output", state(step, e.stateJson()));
        if (e.routeTargets() != null) {
            // The route chose the next node from the output state.
            step.putObject("route").set("targets", Json.toNode(e.routeTargets()));
        }
    }

    private void failStep(Instant at, JournalEvent.StepFailed e) {
        ObjectNode step = operation(e.callId()).put(STATUS, FAILED).put(ENDED_AT, at.toString());
        step.set("error", values.text(Redaction.Field.ERROR, null, e.error()));
    }

    private ObjectNode state(ObjectNode step, String stateJson) {
        return values.json(Redaction.Field.STATE, step.path("node").asText(), stateJson);
    }

    /** Adds the messages that are sent from here on, after all those that were sent before. */
    private void startSegment(Instant at, JournalEvent.SegmentStarted e) {
        List<Message> own = e.messages().subList(e.earlier(), e.messages().size());
        for (Message message : own) {
            resultTools.offeredIn(message);
        }
        e.savedResults().forEach(saved -> resultTools.offered(saved.tool()));
        if (e.summary() != null && e.earlier() == 0
                && own.getFirst().parts().getFirst() instanceof Part.Text text) {
            resultTools.summary(text.text(), e.summary().tools());
        }
        firstMessage = messages.size();
        messages.addAll(own);
        usage = e.usage();
        cost = e.cost();
        if (!run.has("segments")) {
            run.putArray("segments");
        }
        ObjectNode segment = ((ArrayNode) run.get("segments")).addObject()
                .put("startedAt", at.toString())
                .put("reason", ConversationWriter.lowerCase(e.reason()))
                .put("firstMessage", firstMessage)
                .put("messageCount", own.size());
        startWith(e.added());
        if (!firstTools.isEmpty()) {
            segment.set("tools", ConversationWriter.tools(with(
                    changedTo == null ? started.tools() : changedTo.tools(), e.added())));
        }
        if (e.earlier() > 0) {
            segment.put(EARLIER_MESSAGES, e.earlier());
        } else if (e.summary() != null) {
            segment.set("summary", values.derived(
                    Set.copyOf(e.summary().tools()), e.summary().text()));
        }
    }

    private void startModelCall(Instant at, JournalEvent.ModelCallStarted e) {
        ObjectNode call = startOperation(at, e.callId(), "model_call", e.causedBy())
                .put("provider", e.provider())
                .put("model", e.model());
        int maxOutputTokens = changedTo == null
                ? started.maxOutputTokens()
                : changedTo.maxOutputTokens();
        String outputSchema = changedTo == null
                ? started.outputSchemaJson()
                : changedTo.outputSchemaJson();
        ObjectNode request = call.putObject("request")
                .put("messageCount", e.summarising() == null
                        ? firstMessage + e.messageCount()
                        : e.messageCount())
                .put("maxOutputTokens", maxOutputTokens);
        if (e.summaryTools() != null) {
            summaryTools.put(e.callId(), Set.copyOf(e.summaryTools()));
        }
        if (e.summarising() != null) {
            summarising.put(e.callId(), e.summarising());
            call.put("purpose", "summary");
            call.putArray("attempts");
            return;
        }
        if (firstMessage > 0) {
            request.put("firstMessage", firstMessage);
        }
        if (e.earlierMessageCount() != null) {
            request.put(EARLIER_MESSAGES, e.earlierMessageCount());
        }
        if (outputSchema != null) {
            request.set("outputSchema", Json.parse(outputSchema));
        }
        call.putArray("attempts");
    }

    /** What a call sent, or what the run couldn't send because it was too much. */
    private void addContext(JournalEvent.ContextAssembled e) {
        ObjectNode context = e.callId() == null
                ? run.putObject("context")
                : ((ObjectNode) operation(e.callId()).get("request")).putObject("context");
        context.put("tokens", e.tokens()).put("counted", e.counted());
        if (e.budget() != null) {
            context.put("budget", e.budget());
        }
        ArrayNode sections = context.putArray("sections");
        for (JournalEvent.ContextSection section : e.sections()) {
            sections.addObject().put("name", section.name()).put("tokens", section.tokens());
        }
        if (e.shortened().isEmpty()) {
            return;
        }
        ArrayNode shortened = context.putArray("shortened");
        for (JournalEvent.ShortenedResult result : e.shortened()) {
            ObjectNode json = shortened.addObject()
                    .put("toolCallId", result.toolCallId())
                    .put("tool", result.tool())
                    .put("size", result.size())
                    .put("sentSize", result.sentSize());
            // The ID is part of a hash of the content, which could confirm a guess.
            if (result.contentId() != null
                    && !values.isRedacted(Redaction.Field.TOOL_RESULT, result.tool())) {
                json.put("contentId", result.contentId());
            }
        }
    }

    private void startAttempt(Instant at, JournalEvent.ModelAttemptStarted e) {
        ObjectNode attempt = attempts(e.callId()).addObject()
                .put("startedAt", at.toString())
                .put("outcome", RUNNING);
        JournalEvent.ModelFallback fallback = fallingBack.remove(e.callId());
        if (fallback != null) {
            attempt.put("provider", fallback.toProvider()).put("model", fallback.toModel());
        }
        ChatRequest changed = e.changedRequest();
        JournalEvent.Summarising summary = summarising.get(e.callId());
        if (summary != null) {
            attempt.set("changedRequest", conversations.writeDerived(
                    changed == null ? summary.request() : changed, Set.copyOf(summary.tools())));
        } else if (changed != null) {
            attempt.set("changedRequest", conversations.write(
                    changed, summaryTools.get(e.callId())));
        } else if (changedTo != null) {
            // The run resumed with a changed agent, so the record's instructions weren't sent.
            JsonNode request = operation(e.callId()).path("request");
            int count = request.path("messageCount").asInt();
            List<ToolSpec> tools = new ArrayList<>(changedTo.tools());
            tools.addAll(firstTools);
            ObjectNode sent = conversations.write(
                    changedTo.instructions(), tools, messages.subList(firstMessage, count));
            ConversationWriter.addTools(sent, laterTools.stream()
                    .filter(later -> later.afterMessage() > firstMessage)
                    .map(later -> new ToolAddition(
                            later.afterMessage() - firstMessage, later.tools()))
                    .toList());
            if (request.has(EARLIER_MESSAGES)) {
                sent.set(EARLIER_MESSAGES, request.get(EARLIER_MESSAGES));
            }
            attempt.set("changedRequest", sent);
        }
    }

    private void failAttempt(Instant at, JournalEvent.ModelAttemptFailed e) {
        ArrayNode attempts = attempts(e.callId());
        // An interceptor can fail a call before any attempt reaches the model.
        ObjectNode attempt = attempts.isEmpty() || !isRunning(attempts.get(attempts.size() - 1))
                ? attempts.addObject().put("startedAt", at.toString())
                : (ObjectNode) attempts.get(attempts.size() - 1);
        attempt.put("outcome", FAILED).put(ENDED_AT, at.toString());
        attempt.set("error", values.text(Redaction.Field.ERROR, null, e.error()));
    }

    /** The call's next attempt goes to another model, because the last one failed. */
    private void fallBack(Instant at, JournalEvent.ModelFallback e) {
        ObjectNode call = operation(e.callId());
        if (!call.has("fallbacks")) {
            call.putArray("fallbacks");
        }
        ObjectNode fallback = ((ArrayNode) call.get("fallbacks")).addObject()
                .put("at", at.toString());
        fallback.putObject("from").put("provider", e.fromProvider()).put("model", e.fromModel());
        fallback.putObject("to").put("provider", e.toProvider()).put("model", e.toModel());
        fallback.set("reason", values.text(Redaction.Field.ERROR, null, e.reason()));
        fallingBack.put(e.callId(), e);
    }

    private void finishModelCall(Instant at, JournalEvent.ModelCallFinished e) {
        endAttempts(operation(e.callId()), at, "succeeded");
        ArrayNode attempts = attempts(e.callId());
        JsonNode answered = attempts.isEmpty() ? null : attempts.get(attempts.size() - 1);
        if (answered != null && answered.has("provider")) {
            // A fallback model answered.
            operation(e.callId()).put("provider", answered.get("provider").asText());
        }
        if (e.cost() != null) {
            operation(e.callId()).set("cost", cost(e.cost()));
        }
        ObjectNode call = operation(e.callId())
                .put(STATUS, "succeeded")
                .put(ENDED_AT, at.toString())
                .put("model", e.response().model())
                .put("responseMessage", messages.size())
                .put("stopReason", ConversationWriter.lowerCase(e.response().stopReason()));
        call.set("usage", usage(e.response().usage()));
        usage = usage.plus(e.response().usage());
        JournalEvent.Summarising summary = summarising.get(e.callId());
        if (summary != null) {
            // Its reasoning isn't used, and could repeat what has to be redacted.
            String text = e.response().message().text();
            resultTools.summary(text, summary.tools());
            summaries.put(e.callId(),
                    new Message(Message.Role.ASSISTANT, List.of(new Part.Text(text))));
            return;
        }
        messages.add(e.response().message());
    }

    private void requestTool(Instant at, JournalEvent.ToolRequested e) {
        rememberArguments(e.callId(), e.call().name(), e.call().argumentsJson());
        startOperation(at, e.callId(), "tool_call", List.of(e.modelCallId()))
                .put("toolCallId", e.call().id())
                .put("tool", e.call().name())
                .put("effect", ConversationWriter.lowerCase(e.effect()))
                .set(ARGUMENTS, arguments(e.call().name(), e.call().argumentsJson()));
    }

    private void rememberArguments(String callId, String tool, String argumentsJson) {
        if (tool.equals(ContextPolicy.READ_RESULT)) {
            readArguments.put(callId, argumentsJson);
        }
    }

    private void startTool(JournalEvent.ToolStarted e) {
        ObjectNode call = operation(e.callId())
                .put(STATUS, RUNNING)
                .put("idempotencyKey", e.idempotencyKey());
        rememberArguments(e.callId(), toolName(call), e.argumentsJson());
        call.set(ARGUMENTS, arguments(toolName(call), e.argumentsJson()));
    }

    private void pauseRun(JournalEvent.RunPaused e) {
        run.put(STATUS, AWAITING_DECISION);
        usage = e.usage();
        cost = e.cost();
        // A run pauses only once its other calls have finished or wait, so a step or a call of
        // another agent that is still running waits for a decision in the run it started, or in
        // a parallel branch.
        operations.values().stream()
                .filter(operation -> operation.path("type").asText().equals(STEP)
                        || operation.has("childRunId"))
                .filter(RunRecordWriter::isRunningOperation)
                .forEach(operation -> {
                    operation.put(STATUS, AWAITING_DECISION);
                    waitingInside.add(operation.path("id").asText());
                });
    }

    private void resumeRun(Instant at, JournalEvent.RunResumed e) {
        run.put(STATUS, RUNNING);
        waitingInside.forEach(id -> operation(id).put(STATUS, RUNNING));
        waitingInside.clear();
        if (e.changedTo() != null) {
            changedTo = e.changedTo();
            resultTools.offered(changedTo.tools());
        }
        // A model call that was in progress when the run stopped is made again.
        operations.values().stream()
                .filter(operation -> operation.path("type").asText().equals("model_call"))
                .filter(RunRecordWriter::isRunningOperation)
                .forEach(operation -> {
                    operation.put(STATUS, CANCELLED).put(ENDED_AT, at.toString());
                    endAttempts(operation, at, CANCELLED);
                });
    }

    private void decide(Instant at, JournalEvent.DecisionMade e) {
        ObjectNode call = operation(e.callId());
        if (call.path("type").asText().equals(STEP)) {
            decideStep(at, call, e);
            return;
        }
        String tool = toolName(call);
        ObjectNode decision = Json.object()
                .put("outcome", ConversationWriter.lowerCase(e.outcome()))
                .put("decidedBy", e.decidedBy())
                .put("decidedAt", at.toString());
        if (e.reason() != null) {
            decision.set("reason", values.text(Redaction.Field.DECISION_REASON, tool, e.reason()));
        }
        if (e.argumentsJson() != null) {
            decision.set("originalArguments", call.get(ARGUMENTS));
            call.set(ARGUMENTS, arguments(tool, e.argumentsJson()));
        }
        call.set(DECISION, decision);
        call.put(STATUS, RUNNING);
    }

    private void decideStep(Instant at, ObjectNode step, JournalEvent.DecisionMade e) {
        ObjectNode decision = Json.object()
                .put("outcome", ConversationWriter.lowerCase(e.outcome()))
                .put("decidedBy", e.decidedBy())
                .put("decidedAt", at.toString());
        if (e.reason() != null) {
            decision.set("reason", values.text(
                    Redaction.Field.DECISION_REASON, step.path("node").asText(), e.reason()));
        }
        if (e.argumentsJson() != null) {
            decision.set("originalInput", step.get(INPUT));
            step.set(INPUT, state(step, e.argumentsJson()));
        }
        step.set(DECISION, decision);
        step.put(STATUS, RUNNING);
    }

    private void finishTool(Instant at, JournalEvent.ToolFinished e) {
        ObjectNode call = operation(e.callId());
        boolean rejected = call.path(DECISION).path("outcome").asText().equals("rejected");
        call.put(STATUS, rejected ? "rejected" : e.output().error() ? FAILED : "succeeded")
                .put(ENDED_AT, at.toString());
        String tool = toolName(call);
        if (tool.equals(ContextPolicy.READ_RESULT)) {
            resultTools.read(call.get("toolCallId").asText(), e.readFrom());
            call.set(ARGUMENTS, values.arguments(tool, resultTools.of(tool, e.readFrom()),
                    readArguments.get(e.callId())));
        }
        Set<String> tools = resultTools.of(tool, e.readFrom());
        call.set("result", values.toolResult(tools, e.output().content()));
        if (values.isResultRedacted(tools)) {
            return;
        }
        if (!e.output().sources().isEmpty()) {
            call.set("sources", Json.toNode(e.output().sources()));
        }
        if (e.content() != null) {
            call.putObject("resultContent")
                    .put("id", e.content().id())
                    .put("size", e.content().size())
                    .put("sha256", e.content().sha256());
        }
    }

    private void finishRun(Instant at, JournalEvent.RunFinished e) {
        run.put(STATUS, ConversationWriter.lowerCase(e.status())).put(ENDED_AT, at.toString());
        usage = e.usage();
        cost = e.cost();
        if (e.outputJson() != null) {
            run.set("output", values.json(Redaction.Field.OUTPUT, null, e.outputJson()));
        }
        if (e.error() != null) {
            run.set("error", values.text(Redaction.Field.ERROR, null, e.error()));
        }
        if (e.limit() != null) {
            ObjectNode limit = run.putObject("limit")
                    .put("name", ConversationWriter.lowerCase(e.limit().name()));
            if (e.limit().name() == Limit.COST) {
                // Counted in millionths, shown in the currency.
                limit.put("allowed", BigDecimal.valueOf(e.limit().allowed(), 6))
                        .put("used", BigDecimal.valueOf(e.limit().used(), 6));
            } else {
                limit.put("allowed", e.limit().allowed()).put("used", e.limit().used());
            }
        }
        String modelOutcome = e.status() == RunStatus.FAILED ? FAILED : CANCELLED;
        operations.values().stream()
                .filter(operation -> isRunningOperation(operation)
                        || operation.path(STATUS).asText().equals(AWAITING_DECISION))
                .forEach(operation -> endUnfinished(operation, at, modelOutcome));
    }

    /** Describes a call that was still in progress, or waiting, when the run ended. */
    private static void endUnfinished(ObjectNode operation, Instant at, String modelOutcome) {
        operation.put(ENDED_AT, at.toString());
        if (operation.path("type").asText().equals("model_call")) {
            operation.put(STATUS, modelOutcome);
            endAttempts(operation, at, modelOutcome);
        } else if (operation.path("type").asText().equals(STEP)) {
            operation.put(STATUS, CANCELLED);
        } else if (operation.has("idempotencyKey")) {
            operation.put(STATUS, "interrupted");
            operation.set("result", ValueCapture.notRecorded(
                    "The run ended before the tool did, so its outcome is unknown."));
        } else {
            operation.put(STATUS, CANCELLED);
        }
    }

    private static void endAttempts(ObjectNode modelCall, Instant at, String outcome) {
        for (JsonNode attempt : modelCall.path("attempts")) {
            if (isRunning(attempt)) {
                ((ObjectNode) attempt).put("outcome", outcome).put(ENDED_AT, at.toString());
            }
        }
    }

    private ObjectNode startOperation(Instant at, String id, String type, List<String> causes) {
        ObjectNode operation = Json.object().put("id", id).put("type", type);
        if (!causes.isEmpty()) {
            operation.set("causedBy", Json.toNode(causes));
        }
        operation.put(STATUS, RUNNING).put("startedAt", at.toString());
        operations.put(id, operation);
        return operation;
    }

    private ObjectNode operation(String id) {
        return operations.get(id);
    }

    private ArrayNode attempts(String callId) {
        return (ArrayNode) operation(callId).get("attempts");
    }

    private ObjectNode arguments(String tool, String argumentsJson) {
        // Which tool's result is read is only known when the call ends.
        return values.arguments(tool, resultTools.of(tool, null), argumentsJson);
    }

    private static String toolName(ObjectNode call) {
        return call.get("tool").asText();
    }

    private static boolean isRunning(JsonNode attempt) {
        return attempt.path("outcome").asText().equals(RUNNING);
    }

    private static boolean isRunningOperation(ObjectNode operation) {
        return operation.path(STATUS).asText().equals(RUNNING);
    }

    private static ObjectNode usage(Usage usage) {
        ObjectNode json = Json.object()
                .put("inputTokens", usage.inputTokens())
                .put("outputTokens", usage.outputTokens());
        if (usage.cacheReadInputTokens() > 0) {
            json.put("cacheReadInputTokens", usage.cacheReadInputTokens());
        }
        if (usage.cacheWriteInputTokens() > 0) {
            json.put("cacheWriteInputTokens", usage.cacheWriteInputTokens());
        }
        return json;
    }

    /** A model call's cost, and the prices it was calculated with. */
    private static ObjectNode cost(JournalEvent.ModelCost cost) {
        ObjectNode json = Json.object()
                .put("currency", cost.currency())
                .put("amount", cost.amount())
                .put("inputPerMillionTokens", cost.inputPerMillionTokens())
                .put("outputPerMillionTokens", cost.outputPerMillionTokens());
        if (cost.cacheReadPerMillionTokens() != null) {
            json.put("cacheReadPerMillionTokens", cost.cacheReadPerMillionTokens());
        }
        if (cost.cacheWritePerMillionTokens() != null) {
            json.put("cacheWritePerMillionTokens", cost.cacheWritePerMillionTokens());
        }
        return json;
    }
}
