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
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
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
     * @param added the skills that those earlier turns loaded, and the tools that are sent after
     *     {@code tools} from the start because of them, or null. Not stored when null. Tools that
     *     are sent at their place among the messages of an earlier turn are only named.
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
            @JsonInclude(JsonInclude.Include.NON_NULL) String previousRunId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Added added)
            implements JournalEvent {

        /** A run that starts with nothing but what its agent defines. */
        public RunStarted(String agentName, String fingerprint, String parentRunId,
                String parentCallId, String instructions, List<ToolSpec> tools,
                String outputSchemaJson, int maxOutputTokens, Message input, String user,
                String tenant, String conversationId, String previousRunId) {
            this(agentName, fingerprint, parentRunId, parentCallId, instructions, tools,
                    outputSchemaJson, maxOutputTokens, input, user, tenant, conversationId,
                    previousRunId, null);
        }
    }

    /**
     * What a conversation has beyond the agent's definition when a run or segment starts.
     *
     * @param skills the skills loaded so far, in alphabetical order
     * @param tools the added tools that are sent after those of the definition, in order
     * @param earlierTools the names of other tools that earlier turns added, whose results the
     *     conversation can have, or null if there are none. Not stored when null.
     */
    record Added(
            List<LoadedSkill> skills,
            List<ToolSpec> tools,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> earlierTools) {}

    /** @param contentHash identifies what the skill said when it was loaded */
    record LoadedSkill(String name, String contentHash) {}

    /**
     * A call to {@code load_skill} gave the model a skill's instructions. Written together with
     * the call's {@link ToolFinished}. A skill can be loaded again, which changes nothing else.
     * Its tools are added just before the next model call.
     */
    record SkillLoaded(String callId, LoadedSkill skill) implements JournalEvent {}

    /**
     * Tools were added to the conversation, without changing the tools it started with. Written
     * together with the start of the model call that first had them. If the model doesn't accept
     * added tools, a {@link SegmentStarted} has them instead.
     *
     * @param afterMessage how many of the run's own messages in this segment come before them
     */
    record ToolsAdded(int afterMessage, List<ToolSpec> tools) implements JournalEvent {}

    /**
     * Tools were chosen, to be added just before the next model call. Written as soon as the
     * choice is made, so that it isn't made again: with {@link RunStarted} or on its own if the
     * agent's selector chose, and with the call's {@link ToolFinished} if the model searched.
     *
     * @param callId the call that found them, or null if the selector chose them. Not stored when
     *     null.
     * @param tools their names, without those that the model already had. A selector can choose
     *     none.
     */
    record ToolsSelected(
            @JsonInclude(JsonInclude.Include.NON_NULL) String callId,
            List<String> tools)
            implements JournalEvent {}

    /** Tool results or a repair request joined the conversation. */
    record MessageAdded(Message message) implements JournalEvent {}

    /**
     * @param messageCount how many of the run's own messages were sent
     * @param earlierMessageCount how many messages of earlier turns were sent before them, or
     *     null if there were none. Not stored when null.
     * @param summaryTools the tools whose arguments and results can be repeated by the summary
     *     that the first message sent starts with. Not stored when null, if there is no summary.
     * @param summarising set if the call summarises the conversation instead of continuing it.
     *     Its response then doesn't join the conversation. Not stored when null.
     */
    record ModelCallStarted(
            String callId,
            List<String> causedBy,
            String provider,
            String model,
            int messageCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer earlierMessageCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> summaryTools,
            @JsonInclude(JsonInclude.Include.NON_NULL) Summarising summarising)
            implements JournalEvent {

        /** A call that continues a conversation without a summary. */
        public ModelCallStarted(String callId, List<String> causedBy, String provider,
                String model, int messageCount, Integer earlierMessageCount) {
            this(callId, causedBy, provider, model, messageCount, earlierMessageCount, null, null);
        }
    }

    /**
     * What a summarising call sends, and the plan it belongs to, so that a resumed run goes on
     * with the same plan and uses the answers it already has.
     *
     * @param tools the tools whose arguments and results the request can repeat
     * @param keptFrom the position, among all messages that would have been sent, of the first
     *     one that is kept
     * @param maxInputTokens the most that one summarising call may send
     * @param maxSummaryTokens the longest summary
     * @param rate tokens for each token that is estimated from the length of a text
     * @param budget the context budget that the plan was made for
     */
    record Summarising(ChatRequest request, List<String> tools, int keptFrom,
            long maxInputTokens, long maxSummaryTokens, double rate, long budget) {}

    /** Why a new segment of the conversation started. New reasons may be added. */
    enum SegmentReason {
        /** The conversation came close to its context budget. */
        CONTEXT,
        /** The run resumed with an agent that has other instructions, tools or output. */
        AGENT_CHANGED,
        /** Tools were added, and the model only accepts tools at the start of a conversation. */
        TOOLS_ADDED
    }

    /**
     * The model is sent a new conversation from here on. This is a checkpoint: together with what
     * follows, it says everything that is needed to resume the run or to continue its
     * conversation, so nothing before it has to be read. It is written between model calls, when
     * every tool call has its result, in one append with the start of the next model call.
     *
     * @param run what {@link RunStarted} said about the run
     * @param fingerprint the agent's fingerprint at this point
     * @param summary what the first message starts with, or null if nothing was ever summarised.
     *     Not stored when null.
     * @param messages everything that is sent from here on, oldest first, without any earlier
     *     reasoning
     * @param earlier how many of them, from the start, are of earlier turns and were not touched
     *     by a summary of this run
     * @param input the position of the run's latest input, after the {@code earlier} ones
     * @param firstMessage how many of its own messages the run had added before, which is the
     *     position of the first one here that is not {@code earlier}
     * @param causedBy what led to the next model call
     * @param lastCallNumber the highest call number used so far
     * @param modelCalls how many requests were sent, by the run and the runs it called. The same
     *     applies to {@code usage} and {@code cost}.
     * @param savedResults the large results that the model can still know of, and so may read
     * @param traces those of the run's segments so far
     * @param rate tokens for each estimated token, as measured before
     * @param added the skills that the conversation has loaded, and every tool that was added to
     *     those of the agent's definition, or null if there are none. Not stored when null.
     */
    record SegmentStarted(
            SegmentReason reason,
            RunOrigin run,
            String fingerprint,
            @JsonInclude(JsonInclude.Include.NON_NULL) Summary summary,
            List<Message> messages,
            int earlier,
            int input,
            int firstMessage,
            List<String> causedBy,
            int lastCallNumber,
            int modelCalls,
            Usage usage,
            RunCost cost,
            List<SavedResult> savedResults,
            List<TraceRef> traces,
            double rate,
            @JsonInclude(JsonInclude.Include.NON_NULL) Added added)
            implements JournalEvent {

        /** A segment that has only the tools of the agent's definition. */
        public SegmentStarted(SegmentReason reason, RunOrigin run, String fingerprint,
                Summary summary, List<Message> messages, int earlier, int input,
                int firstMessage, List<String> causedBy, int lastCallNumber, int modelCalls,
                Usage usage, RunCost cost, List<SavedResult> savedResults,
                List<TraceRef> traces, double rate) {
            this(reason, run, fingerprint, summary, messages, earlier, input, firstMessage,
                    causedBy, lastCallNumber, modelCalls, usage, cost, savedResults, traces,
                    rate, null);
        }
    }

    /** The parts of {@link RunStarted} that matter for as long as the run exists. */
    record RunOrigin(
            String agentName,
            String parentRunId,
            String parentCallId,
            String user,
            String tenant,
            String conversationId,
            String previousRunId) {

        public static RunOrigin of(RunStarted started) {
            return new RunOrigin(started.agentName(), started.parentRunId(),
                    started.parentCallId(), started.user(), started.tenant(),
                    started.conversationId(), started.previousRunId());
        }
    }

    /**
     * @param text the summary itself, without what introduces it to the model
     * @param tools the tools whose arguments and results it can repeat
     */
    record Summary(String text, List<String> tools) {}

    /** @param runId the run that saved it, which can be an earlier turn */
    record SavedResult(String runId, String tool, ContentRef content) {}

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
