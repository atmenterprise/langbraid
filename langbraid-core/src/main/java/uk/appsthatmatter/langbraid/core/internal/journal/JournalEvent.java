// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.journal;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.run.Limit;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** What a journal entry says happened. Changing a record changes the stored format. */
public sealed interface JournalEvent {

    /**
     * @param parentRunId the calling run, or null. The same applies to {@code parentCallId}.
     * @param user who the run works for, or null. The same applies to {@code tenant}. Neither is
     *     stored when null, as in journals written before 0.1.2.
     * @param conversationId the conversation that the run is a turn of, or null. Not stored when
     *     null.
     * @param previousRunId the completed turn that this one continues from, whose messages come
     *     before this run's own, or null. Not stored when null.
     */
    record RunStarted(
            String agentName,
            String fingerprint,
            String parentRunId,
            String parentCallId,
            String instructions,
            List<ToolSpec> tools,
            String outputSchemaJson,
            int maxOutputTokens,
            Message input,
            @JsonInclude(JsonInclude.Include.NON_NULL) String user,
            @JsonInclude(JsonInclude.Include.NON_NULL) String tenant,
            @JsonInclude(JsonInclude.Include.NON_NULL) String conversationId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String previousRunId)
            implements JournalEvent {}

    /** Tool results or a repair request joined the conversation. */
    record MessageAdded(Message message) implements JournalEvent {}

    /**
     * @param messageCount how many of the run's own messages were sent
     * @param earlierMessageCount how many messages of earlier turns were sent before them, or
     *     null if there were none. Not stored when null.
     */
    record ModelCallStarted(
            String callId,
            List<String> causedBy,
            String provider,
            String model,
            int messageCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer earlierMessageCount)
            implements JournalEvent {}

    /**
     * What a model call sends, in tokens. Written together with {@link ModelCallStarted}, or with
     * {@link RunFinished} if the call didn't fit.
     *
     * @param callId the model call, or null if it wasn't made because it didn't fit
     * @param tokens all input tokens, which is the sum of the sections
     * @param counted whether the provider counted them, or false if they are an estimate
     * @param budget the most that was allowed, or null for no limit
     * @param shortened the tool results that joined the conversation only in part
     */
    record ContextAssembled(
            String callId,
            long tokens,
            boolean counted,
            Long budget,
            List<ContextSection> sections,
            List<ShortenedResult> shortened)
            implements JournalEvent {}

    /** @param name such as {@code instructions}. New names may be added. */
    record ContextSection(String name, long tokens) {}

    /**
     * @param toolCallId the model's ID for the call
     * @param size the size of the whole result, in bytes of UTF-8
     * @param sentSize the size of what the model gets, including what says that it is not all
     * @param contentId where the model can read the rest, or null if it can't
     */
    record ShortenedResult(
            String toolCallId, String tool, long size, long sentSize, String contentId) {}

    /** @param changedRequest what was sent if an interceptor changed it, otherwise null */
    record ModelAttemptStarted(String callId, ChatRequest changedRequest)
            implements JournalEvent {}

    record ModelAttemptFailed(String callId, String error) implements JournalEvent {}

    /**
     * A model failed before sending any output, so the next attempt goes to another model.
     *
     * @param reason why the model was left
     */
    record ModelFallback(
            String callId,
            String fromProvider,
            String fromModel,
            String toProvider,
            String toModel,
            String reason)
            implements JournalEvent {}

    /**
     * The response also joins the conversation.
     *
     * @param cost what the response cost, or null if the agent has no price for the model
     */
    record ModelCallFinished(String callId, ChatResponse response, ModelCost cost)
            implements JournalEvent {}

    /**
     * What a model call cost, and the price it was calculated with.
     *
     * @param provider the model that answered, which may be a fallback
     * @param cacheReadPerMillionTokens the price of input read from a cache, or null if it cost
     *     the same as other input. The same applies to {@code cacheWritePerMillionTokens}.
     *     Neither is stored when null.
     */
    record ModelCost(
            String provider,
            String model,
            String currency,
            BigDecimal inputPerMillionTokens,
            BigDecimal outputPerMillionTokens,
            BigDecimal amount,
            @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal cacheReadPerMillionTokens,
            @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal cacheWritePerMillionTokens) {}

    record ToolRequested(String callId, String modelCallId, Part.ToolCall call, ToolEffect effect)
            implements JournalEvent {}

    /** Written just before the tool runs, with the arguments it is about to receive. */
    record ToolStarted(String callId, String argumentsJson, String idempotencyKey)
            implements JournalEvent {}

    record AgentCalled(String callId, String childRunId) implements JournalEvent {}

    /**
     * @param output what the model gets, which is only a preview if {@code content} is set
     * @param content where the whole result was saved because it is large, or null. Not stored
     *     when null, as in journals written before 0.1.2.
     * @param readFrom for {@code read_result}, the tool whose saved result this is part of, or
     *     null. Not stored when null.
     */
    record ToolFinished(
            String callId,
            ToolOutput output,
            @JsonInclude(JsonInclude.Include.NON_NULL) ContentRef content,
            @JsonInclude(JsonInclude.Include.NON_NULL) String readFrom)
            implements JournalEvent {

        /** A result that was not saved elsewhere. */
        public ToolFinished(String callId, ToolOutput output) {
            this(callId, output, null, null);
        }
    }

    /**
     * @param outputJson the answer, or null
     * @param error why the run failed, or null
     * @param limit the limit reached, or null
     * @param cost what the run's model calls cost, including the runs it called, or null if it
     *     has no prices
     * @param givenUpIn if this is the run's only entry, because it was a turn that was given up
     *     before it started, the conversation that lists it, otherwise null. Not stored when null.
     */
    record RunFinished(
            RunStatus status,
            String outputJson,
            String error,
            LimitUse limit,
            Usage usage,
            RunCost cost,
            @JsonInclude(JsonInclude.Include.NON_NULL) String givenUpIn)
            implements JournalEvent {

        /** The end of a run that started. */
        public RunFinished(RunStatus status, String outputJson, String error, LimitUse limit,
                Usage usage, RunCost cost) {
            this(status, outputJson, error, limit, usage, cost, null);
        }
    }

    /** A run's cost so far, rounded up to millionths. */
    record RunCost(String currency, BigDecimal amount) {}

    record LimitUse(Limit name, long allowed, long used) {}

    /** The call needs a person's decision before it can run, or run again. */
    record DecisionRequested(String callId, PendingDecision.Reason reason)
            implements JournalEvent {}

    /** The run is waiting for decisions. Nothing more is written until it resumes. */
    record RunPaused(Usage usage, RunCost cost) implements JournalEvent {}

    /**
     * A new segment of the run started, after a pause or crash.
     *
     * @param changedTo the agent's new definition if it changed and the application allowed
     *     that, otherwise null
     */
    record RunResumed(String fingerprint, Definition changedTo) implements JournalEvent {}

    /** What the model is sent, apart from the conversation. */
    record Definition(
            String instructions, List<ToolSpec> tools, String outputSchemaJson, int maxOutputTokens) {}

    /**
     * @param reason why the call was rejected, or null
     * @param argumentsJson the replacement arguments, or null
     */
    record DecisionMade(
            String callId,
            Decision.Outcome outcome,
            String decidedBy,
            String reason,
            String argumentsJson)
            implements JournalEvent {}

    /** Identifies the trace of the current segment, so that the record can link to it. */
    record TraceRecorded(String traceId, String spanId) implements JournalEvent {}

    /**
     * A graph run started. Graph runs write this instead of {@link RunStarted}.
     *
     * @param parentRunId the calling run, or null. The same applies to {@code parentCallId}.
     * @param user who the run works for, or null. The same applies to {@code tenant}. Neither is
     *     stored when null, as in journals written before 0.1.2.
     */
    record GraphStarted(
            String graphName,
            String fingerprint,
            String parentRunId,
            String parentCallId,
            String stateJson,
            @JsonInclude(JsonInclude.Include.NON_NULL) String user,
            @JsonInclude(JsonInclude.Include.NON_NULL) String tenant)
            implements JournalEvent {}

    /**
     * A graph reached a step. Nothing has run yet.
     *
     * @param path identifies this visit to the step within the run, the same way on every resume
     * @param causedBy the steps that led here
     * @param stateJson the state the step will receive, unless a decision replaces it
     */
    record StepRequested(
            String callId,
            String path,
            String node,
            List<String> causedBy,
            ToolEffect effect,
            String stateJson)
            implements JournalEvent {}

    /** Written just before the step runs, with the state it is about to receive. */
    record StepStarted(String callId, String stateJson) implements JournalEvent {}

    /**
     * @param stateJson the state the step returned, which chose the route
     * @param next the node the graph goes to next, or {@code END}
     * @param branchEnds for a parallel step, the last step of each branch, otherwise null
     * @param routeTargets if a route chose {@code next}, every target it could have chosen,
     *     otherwise null
     */
    record StepFinished(
            String callId,
            String stateJson,
            String next,
            List<String> branchEnds,
            List<String> routeTargets)
            implements JournalEvent {}

    /** The step failed, so the graph run fails too. */
    record StepFailed(String callId, String error) implements JournalEvent {}
}
