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
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Stream;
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
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * The completed turns that a run in a conversation continues from. This is the only place that
 * loads them. What is stored is never changed: what can't be sent again is left out here, the
 * same way each time.
 *
 * <p>A turn's latest segment already starts with everything that came before it, so the turns
 * before such a turn are not read. Without compaction there are no segments, unless an agent
 * changed or tools were added during a run, and each new turn reads all turns before it.
 *
 * <p>The skills that earlier turns loaded stay loaded, for every agent that has them, because
 * their instructions and the calls to their tools are still in the messages. A turn that
 * continues from the same agent and model is sent the added tools exactly where they were added,
 * so the reasoning after them stays valid. Otherwise it starts with them.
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
     * @param firstTools the added tools that were sent from the start, after the agent's own
     */
    record Origin(String fingerprint, String provider, String model, List<ToolSpec> firstTools) {

        static Origin of(String fingerprint, ModelInfo model, List<ToolSpec> firstTools) {
            return new Origin(fingerprint, model.provider(), model.model(), firstTools);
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
     * @param skills those loaded up to the end of the turn, including by turns before it
     * @param firstTools the added tools that it started with
     * @param laterTools the tools it added, by their position in {@code messages}
     */
    private record Completed(RunId previous, List<Message> messages,
            JournalEvent.Summary summary, boolean isSegment, Origin origin,
            List<SavedResults.Saved> savedResults, Origin lastCall,
            ContextAssembler.Reported reported, List<JournalEvent.LoadedSkill> skills,
            List<ToolSpec> firstTools, List<ToolAddition> laterTools) {}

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
        Map<String, JournalEvent.LoadedSkill> skills = new TreeMap<>();
        List<ToolSpec> firstTools = List.of();
        List<ToolAddition> laterTools = new ArrayList<>();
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
                    if (e.added() != null) {
                        firstTools = e.added().tools();
                        e.added().skills().forEach(skill -> skills.put(skill.name(), skill));
                    }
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
                    laterTools.clear();
                    skills.clear();
                    firstTools = e.added() == null ? List.of() : e.added().tools();
                    if (e.added() != null) {
                        e.added().skills().forEach(skill -> skills.put(skill.name(), skill));
                    }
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
                case JournalEvent.SkillLoaded e -> skills.put(e.skill().name(), e.skill());
                // The message before them is already added, so this is their position.
                case JournalEvent.ToolsAdded e ->
                        laterTools.add(new ToolAddition(messages.size(), e.tools()));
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
                    origins.add(new Origin(
                            fingerprint, answering.provider(), answering.model(), firstTools));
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
                new Origin(fingerprint, called.provider(), called.model(), firstTools), reported,
                List.copyOf(skills.values()), firstTools, laterTools);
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

    /** The skills that the turns loaded, in alphabetical order. */
    List<JournalEvent.LoadedSkill> skills() {
        return turns.isEmpty() ? List.of() : turns.getLast().skills();
    }

    /** The names of all tools that were added in the turns, oldest first. */
    List<String> addedTools() {
        return turns.stream().flatMap(EarlierTurns::addedIn).distinct().toList();
    }

    private static Stream<String> addedIn(Completed turn) {
        return Stream.concat(turn.firstTools().stream(),
                        turn.laterTools().stream().flatMap(later -> later.tools().stream()))
                .map(ToolSpec::name);
    }

    private static Stream<String> toolsOf(Completed turn) {
        return Stream.concat(addedIn(turn), toolsUsedIn(turn.messages()).stream());
    }

    /**
     * The tools that the turns used. Another agent can have offered them without adding them, and
     * one with a tool selector goes on offering them.
     */
    Set<String> usedTools() {
        Set<String> used = new TreeSet<>();
        turns.forEach(turn -> used.addAll(toolsUsedIn(turn.messages())));
        return used;
    }

    /** The tools that gave a result. An error can also say that there is no such tool. */
    static Set<String> toolsUsedIn(List<Message> messages) {
        Set<String> used = new TreeSet<>();
        for (Message message : messages) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolResult result && !result.error()) {
                    used.add(result.toolName());
                }
            }
        }
        return used;
    }

    /**
     * Decides what a new turn depends on. It starts with the same tools as the last turn if it
     * can go on exactly like it, and otherwise with every added tool.
     *
     * @param model the model that it calls
     * @param added every tool that was added before and is still there
     */
    Origin next(String fingerprint, ModelInfo model, List<ToolSpec> added) {
        if (!turns.isEmpty()) {
            Origin same = Origin.of(fingerprint, model, turns.getLast().firstTools());
            boolean isAccepted = model.supports(ModelInfo.Capability.TOOL_ADDITIONS)
                    || laterTools(same).isEmpty();
            if (same.equals(turns.getLast().origin()) && isAccepted) {
                return same;
            }
        }
        return Origin.of(fingerprint, model, added);
    }

    private List<ToolAddition> laterTools(Origin current) {
        return turns.stream().filter(turn -> current.equals(turn.origin()))
                .flatMap(turn -> turn.laterTools().stream()).toList();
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

    /**
     * What to send before the current run's own messages.
     *
     * @param laterTools the tools that were added, by their position in the messages
     */
    record Sent(List<Message> messages, List<ToolAddition> laterTools) {}

    private record ModelName(String provider, String model) {}

    /**
     * The messages to send before the current run's own.
     *
     * <p>Reasoning is kept only from turns whose every response came from the same instructions,
     * tools, output and model as the current ones, because a provider can reject it otherwise.
     * The rule depends on nothing else, so reasoning that is sent again always follows the same
     * messages as when it was written.
     *
     * @param hasOwnTools whether the current agent always has tools. If not, this is decided for
     *     each turn, always the same way: by whether it had a tool that can be called now.
     * @param canCall whether a tool can be called, which tells if there are tools for the steps
     *     of a turn that used it. If not, the steps between an
     *     earlier input and its answer are left out too, because a provider can reject their
     *     tool calls, and an answer that was submitted by a call becomes text.
     */
    Sent sent(Origin current, boolean hasOwnTools, Predicate<String> canCall, Prompts prompts) {
        List<Message> messages = new ArrayList<>();
        List<ToolAddition> laterTools = new ArrayList<>();
        for (Completed turn : turns) {
            if (hasOwnTools || toolsOf(turn).anyMatch(canCall)) {
                boolean isSame = current.equals(turn.origin());
                if (isSame) {
                    // Only an answer after all of them can be left out of such a turn.
                    turn.laterTools().forEach(later -> laterTools.add(new ToolAddition(
                            messages.size() + later.afterMessage(), later.tools())));
                }
                add(messages, turn, isSame, prompts);
            } else {
                addText(messages, turn, current.equals(turn.origin()), prompts);
            }
        }
        return new Sent(messages, laterTools);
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
