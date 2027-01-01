// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.internal.journal.ConversationLog;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * The completed turns that a run in a conversation continues from. This is the only place that
 * loads them. What is stored is never changed: what can't be sent again is left out here, the
 * same way each time.
 *
 * <p>A turn's latest segment already starts with everything that came before it, so the turns
 * before such a turn are not read. Without compaction there are no segments, unless an agent
 * changed during a run, and each new turn reads all turns before it.
 */
final class EarlierTurns {

    static final EarlierTurns NONE = new EarlierTurns(List.of());

    /** Oldest first. */
    private final List<Completed> turns;

    private EarlierTurns(List<Completed> turns) {
        this.turns = List.copyOf(turns);
    }

    /**
     * What a response depended on, apart from the messages.
     *
     * @param fingerprint the agent's instructions, tools and output
     * @param provider of the model that answered, which may be a fallback
     */
    record Origin(String fingerprint, String provider, String model) {

        static Origin of(String fingerprint, ModelInfo model) {
            return new Origin(fingerprint, model.provider(), model.model());
        }
    }

    /**
     * @param origin what every response of the turn depended on, or null if they differ or
     *     something else changed what was sent, so that its reasoning can't be sent again
     * @param summary what the first message starts with, or null
     * @param isSegment whether the messages are those of a segment, which starts with those of
     *     the turns before it
     * @param savedResults the large tool results that the turn saved, or that its segment started
     *     with
     * @param lastCall what the turn's last call was asked with
     * @param reported what the provider said about that call, or null
     */
    private record Completed(RunId previous, List<Message> messages,
            JournalEvent.Summary summary, boolean isSegment, Origin origin,
            List<SavedResults.Saved> savedResults, Origin lastCall,
            ContextAssembler.Reported reported) {}

    /**
     * Follows the turns back from the last completed one.
     *
     * @param last the run to continue from, or null for the first turn
     * @throws MissingTurnException if the store no longer has one of the runs
     */
    static EarlierTurns load(RunStore store, ConversationId conversation, RunId last) {
        Deque<Completed> turns = new ArrayDeque<>();
        for (RunId run = last; run != null; run = turns.getFirst().previous()) {
            List<JournalEntry> journal = JournalCodec.readLatestSegment(store, run);
            if (!ConversationLog.isTurnOf(conversation, journal)) {
                throw new MissingTurnException(conversation, run);
            }
            turns.addFirst(read(run, journal));
        }
        return new EarlierTurns(List.copyOf(turns));
    }

    private static Completed read(RunId run, List<JournalEntry> journal) {
        Map<String, String> tools = new HashMap<>();
        List<SavedResults.Saved> saved = new ArrayList<>();
        boolean attempted = false;
        ChatRequest changedRequest = null;
        ContextAssembler.Reported reported = null;
        List<Message> messages = new ArrayList<>();
        Set<Origin> origins = new HashSet<>();
        boolean reusable = true;
        RunId previous = null;
        String fingerprint = null;
        ModelName called = null;
        ModelName fallback = null;
        ModelName answering = null;
        JournalEvent.Summary summary = null;
        boolean isSegment = false;
        boolean summarising = false;
        for (JournalEntry entry : journal) {
            JournalEvent event = JournalCodec.decode(entry);
            if (event instanceof JournalEvent.ModelCallStarted call) {
                summarising = call.summarising() != null;
            }
            if (summarising && isOfModelCall(event)) {
                // What it said is in the segment that it was made for.
                continue;
            }
            switch (event) {
                case JournalEvent.RunStarted e -> {
                    previous = e.previousRunId() == null ? null : new RunId(e.previousRunId());
                    fingerprint = e.fingerprint();
                    messages.add(e.input());
                }
                case JournalEvent.RunResumed e -> fingerprint = e.fingerprint();
                case JournalEvent.MessageAdded e -> messages.add(e.message());
                case JournalEvent.SegmentStarted e -> {
                    previous = null;
                    fingerprint = e.fingerprint();
                    messages.clear();
                    messages.addAll(e.messages());
                    summary = e.summary();
                    isSegment = true;
                    saved.clear();
                    e.savedResults().forEach(each -> saved.add(SavedResults.Saved.of(each)));
                    // None of the reasoning before it is left.
                    origins.clear();
                    reusable = true;
                }
                case JournalEvent.ModelCallStarted e -> {
                    called = new ModelName(e.provider(), e.model());
                    answering = called;
                    fallback = null;
                    attempted = false;
                    changedRequest = null;
                }
                case JournalEvent.ModelFallback e ->
                        fallback = new ModelName(e.toProvider(), e.toModel());
                case JournalEvent.ModelAttemptStarted e -> {
                    // An attempt goes to the first model unless one just failed over.
                    answering = fallback == null ? called : fallback;
                    fallback = null;
                    // An interceptor sent something other than the messages stored here.
                    reusable &= e.changedRequest() == null;
                    attempted = true;
                    changedRequest = e.changedRequest();
                }
                case JournalEvent.ModelCallFinished e -> {
                    // It was sent everything except the turn's answer.
                    reported = ContextAssembler.reported(-1,
                            e.response().usage().inputTokens(), attempted, changedRequest);
                    messages.add(e.response().message());
                    // A fallback model was sent what suited the first model.
                    reusable &= answering.equals(called);
                    origins.add(new Origin(fingerprint, answering.provider(), answering.model()));
                }
                case JournalEvent.ToolRequested e -> tools.put(e.callId(), e.call().name());
                case JournalEvent.ToolFinished e when e.content() != null ->
                        saved.add(new SavedResults.Saved(
                                run, tools.get(e.callId()), e.content()));
                default -> { }
            }
        }
        return new Completed(previous, messages, summary, isSegment,
                reusable && origins.size() == 1 ? origins.iterator().next() : null, saved,
                new Origin(fingerprint, called.provider(), called.model()), reported);
    }

    private static boolean isOfModelCall(JournalEvent event) {
        return event instanceof JournalEvent.ModelCallStarted
                || event instanceof JournalEvent.ModelAttemptStarted
                || event instanceof JournalEvent.ModelFallback
                || event instanceof JournalEvent.ModelCallFinished;
    }

    /** What the first of the messages starts with, or null if nothing was summarised. */
    JournalEvent.Summary summary() {
        return turns.isEmpty() ? null : turns.getFirst().summary();
    }

    /** The large tool results that the turns saved, oldest first. */
    List<SavedResults.Saved> savedResults() {
        return turns.stream().flatMap(turn -> turn.savedResults().stream()).toList();
    }

    /**
     * What the provider said about the last turn's last call, or null if the next call is not
     * like it.
     */
    ContextAssembler.Reported reported(Origin current) {
        if (turns.isEmpty()) {
            return null;
        }
        Completed last = turns.getLast();
        // Without an origin the reasoning is left out, which the report would still count. What
        // an interceptor changed is the best there is to go by.
        boolean comparable = last.reported() != null && current.equals(last.lastCall())
                && (current.equals(last.origin()) || last.reported().sentSize() != null);
        return comparable ? last.reported() : null;
    }

    private record ModelName(String provider, String model) {}

    /**
     * The messages to send before the current run's own.
     *
     * <p>Reasoning is kept only from turns whose every response came from the same instructions,
     * tools, output and model as the current ones, because a provider can reject it otherwise.
     * The rule depends on nothing else, so reasoning that is sent again always follows the same
     * messages as when it was written.
     *
     * @param hasTools whether the current agent has any tools. If not, the steps between an
     *     earlier input and its answer are left out too, because a provider can reject their
     *     tool calls, and an answer that was submitted by a call becomes text.
     */
    List<Message> messages(Origin current, boolean hasTools, Prompts prompts) {
        List<Message> messages = new ArrayList<>();
        for (Completed turn : turns) {
            if (hasTools) {
                add(messages, turn, current.equals(turn.origin()), prompts);
            } else {
                addText(messages, turn, current.equals(turn.origin()), prompts);
            }
        }
        return messages;
    }

    private static void add(
            List<Message> messages, Completed turn, boolean keepReasoning, Prompts prompts) {
        Message last = turn.messages().getLast();
        for (Message message : turn.messages()) {
            Message sent = keepReasoning ? message : NeutralMessages.withoutReasoning(message);
            // Providers reject an earlier answer that says nothing.
            if ((!keepReasoning || message == last) && NeutralMessages.saysNothing(sent)) {
                continue;
            }
            messages.add(sent);
        }
        // Only the call that submitted the answer has no result, and every call needs one.
        List<Part> results = new ArrayList<>();
        for (Part.ToolCall call : last.toolCalls()) {
            results.add(new Part.ToolResult(
                    call.id(), call.name(), prompts.outputAccepted(), false));
        }
        if (!results.isEmpty()) {
            messages.add(new Message(Message.Role.TOOL, results));
        }
    }

    /**
     * Adds a turn for an agent without tools. If the turn was another agent's, that is only its
     * input and its answer, because what came between belongs to the tool calls.
     */
    private static void addText(
            List<Message> messages, Completed turn, boolean keepReasoning, Prompts prompts) {
        if (keepReasoning) {
            // The turn had no tools either, so only its last answer could need leaving out.
            add(messages, turn, true, Prompts.DEFAULTS);
            return;
        }
        if (turn.isSegment()) {
            addTexts(messages, turn.messages(), prompts);
        } else {
            messages.add(turn.messages().getFirst());
        }
        addAnswer(messages, turn.messages().getLast());
    }

    /** Adds the inputs and answers that a segment has before its last answer. */
    private static void addTexts(
            List<Message> messages, List<Message> segment, Prompts prompts) {
        for (int i = 0; i < segment.size() - 1; i++) {
            Message message = segment.get(i);
            if (message.role() == Message.Role.USER) {
                messages.add(message);
            } else if (message.role() == Message.Role.ASSISTANT
                    && (message.toolCalls().isEmpty()
                            || isAccepted(segment.get(i + 1), prompts))) {
                addAnswer(messages, message);
            }
        }
    }

    /** Whether these results only say that an answer was submitted. */
    private static boolean isAccepted(Message results, Prompts prompts) {
        return results.role() == Message.Role.TOOL && results.parts().stream().allMatch(
                part -> part instanceof Part.ToolResult result
                        && result.content().equals(prompts.outputAccepted()));
    }

    private static void addAnswer(List<Message> messages, Message answer) {
        List<Part> parts = new ArrayList<>();
        for (Part part : NeutralMessages.withoutReasoning(answer).parts()) {
            parts.add(part instanceof Part.ToolCall call
                    ? new Part.Text(call.argumentsJson())
                    : part);
        }
        Message sent = new Message(answer.role(), parts);
        if (!NeutralMessages.saysNothing(sent)) {
            messages.add(sent);
        }
    }
}
