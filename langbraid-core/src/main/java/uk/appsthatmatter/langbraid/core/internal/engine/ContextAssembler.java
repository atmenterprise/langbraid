// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Works out how many tokens each model call of a run sends, and shortens the latest tool results
 * if they don't fit. It never changes a message that was sent before.
 */
final class ContextAssembler {

    private static final Logger LOG = LoggerFactory.getLogger(ContextAssembler.class);

    static final String INSTRUCTIONS = "instructions";
    /** The list of skills, which is the end of the instructions. */
    static final String SKILLS = "skills";
    /** Those from the start of the conversation, and those added later. */
    static final String TOOLS = "tools";
    static final String OUTPUT_SCHEMA = "output_schema";
    /** The latest thing that the user said. */
    static final String INPUT = "input";
    /** What a model call summarises. */
    static final String SUMMARISED = "summarised";
    /** What replaced the older part of the conversation. */
    private static final String SUMMARY = "summary";
    private static final String EARLIER_TURNS = "earlier_turns";
    private static final String MESSAGES = "messages";
    private static final String TOOL_RESULTS = "tool_results";

    /** As {@link ChatRequest#estimatedInputTokens} counts. */
    private static final int CHARACTERS_PER_TOKEN = 4;
    /** From this part of the budget on, an estimate isn't good enough. */
    private static final double NEAR = 0.8;
    /** From this part of the budget on, the conversation is summarised if that saves enough. */
    private static final double CROWDED = 0.85;
    /** So far over the budget, results are shortened before anything is counted. */
    private static final int FAR_OVER = 2;
    /** Shortened results aim a little below the budget, because estimates can be low. */
    private static final double TARGET = 0.9;
    private static final int MAX_TRIES = 4;
    /** Shorter results stay whole. */
    private static final int MIN_RESULT_CHARACTERS = 512;
    private static final int MIN_SHOWN_CHARACTERS = 128;
    /** A short call says nothing about how the model counts text. */
    private static final int MIN_MEASURED_TOKENS = 500;
    private static final double MAX_RATE = 4;

    private final AgentDefinition<?> agent;
    private final RunScope run;
    private final ContextBudget budget;
    private Reported reported;
    /** Tokens for each estimated token, as long as no call of this segment was answered. */
    private double segmentRate = 1;
    private JournalEvent.ContextAssembled decided;

    ContextAssembler(AgentDefinition<?> agent, RunScope run, ContextBudget budget) {
        this.agent = agent;
        this.run = run;
        this.budget = budget;
    }

    /**
     * What the provider said about an earlier call of the run.
     *
     * @param messageCount how many of the run's own messages the call sent, or less than 0 if it
     *     didn't send the last messages of earlier turns either
     * @param sentSize the estimated size of what an interceptor sent instead, or null
     */
    record Reported(int messageCount, long inputTokens, Long sentSize) {}

    /**
     * What one model call sends.
     *
     * @param event what the journal says about it, without the call's ID, or null if nothing is
     *     recorded
     */
    record Assembly(ChatRequest request, JournalEvent.ContextAssembled event) {

        boolean fits() {
            return event == null || event.budget() == null || event.tokens() <= event.budget();
        }

        /**
         * Whether the call would fit without the conversation so far, so that only the history is
         * in the way. Otherwise the instructions, tools and latest input alone are too much.
         */
        boolean fitsWithoutHistory() {
            return tokensWithoutHistory() <= event.budget();
        }

        /** Whether the call takes so much of the budget that the history should get shorter. */
        boolean isCrowded() {
            return event != null && event.budget() != null
                    && event.tokens() > event.budget() * CROWDED;
        }

        /** The tokens of the instructions, tools and latest input. */
        long tokensWithoutHistory() {
            long needed = 0;
            for (JournalEvent.ContextSection section : event.sections()) {
                needed += switch (section.name()) {
                    case INSTRUCTIONS, SKILLS, TOOLS, OUTPUT_SCHEMA, INPUT -> section.tokens();
                    default -> 0;
                };
            }
            return needed;
        }

        JournalEvent.ContextAssembled eventFor(String callId) {
            return new JournalEvent.ContextAssembled(callId, event.tokens(), event.counted(),
                    event.budget(), event.sections(), event.shortened());
        }
    }

    /**
     * Uses what the journal says was decided for a call that was started but not answered, so
     * that a resumed run decides the same when it makes the call again. Null if there is none.
     */
    void decided(JournalEvent.ContextAssembled unanswered) {
        decided = unanswered;
    }

    /** Whether the next call was decided before, and will be sent as it was then. */
    boolean isDecided(boolean unsent) {
        return decided != null && !unsent && Objects.equals(decided.budget(), budget.tokens());
    }

    /** Remembers how many tokens the latest call really had, to correct the next estimates. */
    void answered(Reported value) {
        reported = value;
    }

    /**
     * Forgets what was reported or decided about the messages sent so far.
     *
     * @param rate tokens for each estimated token, as far as known
     */
    void startSegment(double rate) {
        reported = null;
        decided = null;
        segmentRate = rate;
    }

    double segmentRate() {
        return segmentRate;
    }

    /**
     * Tokens for each estimated token, as measured for the conversation so far.
     *
     * @param request what was sent last, or more
     * @param earlier how many of its messages are of earlier turns
     */
    double measuredRate(ChatRequest request, int earlier) {
        return scale(request, earlier).more();
    }

    /**
     * Describes an answered call, or returns null if its usage says nothing.
     *
     * @param attempted whether the model was asked, and not only an interceptor
     * @param changedRequest what was sent if an interceptor changed it, otherwise null
     */
    static Reported reported(int messageCount, long inputTokens, boolean attempted,
            ChatRequest changedRequest) {
        return !attempted || inputTokens <= 0
                ? null
                : new Reported(messageCount, inputTokens,
                        changedRequest == null ? null : size(changedRequest));
    }

    /**
     * Decides what to send.
     *
     * @param request the next request, with everything in full
     * @param conversation where its messages come from
     * @param unsent whether the last message has never been sent, so that it can be shortened
     * @param partials the results in the last message that show part of a saved one
     */
    Assembly assemble(ChatRequest request, Conversation conversation, boolean unsent,
            List<SavedResults.Partial> partials) {
        if (!budget.recorded()) {
            return new Assembly(request, null);
        }
        boolean isDecided = isDecided(unsent);
        JournalEvent.ContextAssembled before = decided;
        decided = null;
        if (isDecided) {
            return new Assembly(request, before);
        }
        boolean canShorten = unsent
                && request.messages().getLast().role() == Message.Role.TOOL;
        Scale scale = scale(request, conversation.earlierSize());
        ChatRequest current = request;
        for (int tries = 1; ; tries++) {
            long size = size(current);
            long tokens = scale.tokens(size);
            boolean counted = false;
            if (isNear(tokens) && !(canShorten && tries == 1 && isFarOver(tokens))) {
                OptionalLong count = count(current);
                if (count.isPresent()) {
                    tokens = count.getAsLong();
                    counted = true;
                    double rate = (double) tokens / size;
                    // The results may have fewer tokens than the rest. The last try allows for it.
                    scale = new Scale(
                            size, tokens, rate, tries < MAX_TRIES - 1 ? rate : Math.min(1, rate));
                }
            }
            if (budget.tokens() != null && tokens > budget.tokens()
                    && canShorten && tries < MAX_TRIES) {
                ChatRequest shorter = shorten(request, current, scale, partials);
                if (shorter != null) {
                    current = shorter;
                    continue;
                }
            }
            return new Assembly(current, new JournalEvent.ContextAssembled(null, tokens, counted,
                    budget.tokens(), sections(current, conversation, tokens),
                    shortened(request, current, partials)));
        }
    }

    private boolean isNear(long tokens) {
        return budget.tokens() != null && tokens >= budget.tokens() * NEAR;
    }

    private boolean isFarOver(long tokens) {
        return tokens / FAR_OVER > budget.tokens();
    }

    /**
     * Turns the size of a request into tokens, from one size whose tokens are known.
     *
     * @param more tokens for each estimated token above that size
     * @param less tokens for each estimated token below it
     */
    private record Scale(long size, long known, double more, double less) {

        long tokens(long other) {
            double change = (other - size) * (other > size ? more : less);
            return Math.max(0, known + (long) Math.ceil(change));
        }

        /** The largest size that has no more than this many tokens. */
        long sizeFor(long tokens) {
            double rate = tokens > known ? more : less;
            return size + (long) Math.floor((tokens - known) / rate);
        }
    }

    private Scale scale(ChatRequest request, int earlier) {
        if (reported == null) {
            return new Scale(0, 0, segmentRate, segmentRate);
        }
        long size = size(with(request, request.messages().subList(
                0, Math.max(0, earlier + reported.messageCount()))));
        long sent = reported.sentSize() == null ? size : reported.sentSize();
        // Less than half of the estimate is not believable, so the budget would be no protection.
        long known = reported.inputTokens() < sent / 2 ? sent : reported.inputTokens();
        double rate = sent < MIN_MEASURED_TOKENS
                ? 1
                : Math.clamp((double) known / sent, 1, MAX_RATE);
        return new Scale(size, known, rate, 1);
    }

    /**
     * Asks the provider, if it can count and nothing may have to be removed first. A failure is
     * no reason to stop the run, because there is an estimate.
     */
    private OptionalLong count(ChatRequest request) {
        if (!agent.modelInterceptors().isEmpty()) {
            return OptionalLong.empty();
        }
        try {
            OptionalLong count = Interruptible.run(
                    run.cancellation(), () -> agent.model().countTokens(request));
            run.control().checkStopped();
            return count.isPresent() && count.getAsLong() > 0 ? count : OptionalLong.empty();
        } catch (ModelException | RuntimeException e) {
            run.control().checkStopped();
            LOG.debug("Tokens could not be counted, so they are estimated", e);
            return OptionalLong.empty();
        }
    }

    /** Returns the request with shorter results, or null if they can't be shorter than now. */
    private ChatRequest shorten(ChatRequest full, ChatRequest current, Scale scale,
            List<SavedResults.Partial> partials) {
        Message results = full.messages().getLast();
        List<Message> others = full.messages().subList(0, full.messages().size() - 1);
        long room = scale.sizeFor((long) (budget.tokens() * TARGET))
                - size(with(full, withoutContent(others, results)));
        long longest = longestResult(results, Math.max(0, room) * CHARACTERS_PER_TOKEN);
        List<Part> parts = new ArrayList<>();
        for (Part part : results.parts()) {
            parts.add(part instanceof Part.ToolResult result
                            && weight(result.content()) > longest
                    ? shorten(result, longest, partial(partials, result))
                    : part);
        }
        List<Message> messages = new ArrayList<>(others);
        messages.add(new Message(results.role(), parts));
        ChatRequest shorter = with(full, messages);
        return size(shorter) < size(current) ? shorter : null;
    }

    /** Keeps the place of the results, because tools can be added after them. */
    private static List<Message> withoutContent(List<Message> others, Message results) {
        List<Message> messages = new ArrayList<>(others);
        messages.add(new Message(results.role(), List.of()));
        return messages;
    }

    /** What each result may weigh, so that short ones stay whole and long ones share the rest. */
    private static long longestResult(Message results, long weight) {
        List<Long> weights = results.parts().stream()
                .filter(Part.ToolResult.class::isInstance)
                .map(part -> weight(((Part.ToolResult) part).content()))
                .sorted()
                .toList();
        long left = weight;
        for (int i = 0; i < weights.size(); i++) {
            long share = left / (weights.size() - i);
            if (weights.get(i) > share) {
                return Math.max(MIN_RESULT_CHARACTERS, share);
            }
            left -= weights.get(i);
        }
        return Long.MAX_VALUE;
    }

    private static SavedResults.Partial partial(
            List<SavedResults.Partial> partials, Part.ToolResult result) {
        return partials.stream()
                .filter(each -> each.toolCallId().equals(result.callId()))
                .findFirst().orElse(null);
    }

    /** @param partial what the result shows, if it is part of a saved one, otherwise null */
    private Part.ToolResult shorten(
            Part.ToolResult result, long longest, SavedResults.Partial partial) {
        String content = result.content();
        if (partial != null) {
            String note = partial.shorter().showing(content, 1);
            if (note != null) {
                // No character weighs more than four, or less than one for each byte.
                int bytes = (int) Math.max(MIN_SHOWN_CHARACTERS, longest - weight(note));
                String shorter = partial.shorter().showing(content, bytes);
                return shorter == null || weight(shorter) >= weight(content)
                        ? result
                        : new Part.ToolResult(
                                result.callId(), result.toolName(), shorter, result.error());
            }
        }
        long size = Excerpt.size(content);
        int note = agent.prompts().resultShortened(result.toolName(), size, size, "").length();
        long room = Math.max(MIN_SHOWN_CHARACTERS, longest - note);
        int shown = 0;
        for (long used = 0; shown < content.length(); shown++) {
            used += weight(content.charAt(shown));
            if (used > room) {
                break;
            }
        }
        if (shown > 0 && shown < content.length() && Character.isSurrogatePair(
                content.charAt(shown - 1), content.charAt(shown))) {
            shown--;
        }
        String start = content.substring(0, shown);
        return new Part.ToolResult(result.callId(), result.toolName(),
                agent.prompts().resultShortened(
                        result.toolName(), Excerpt.size(start), size, start),
                result.error());
    }

    /** What the model gets only in part: results that were saved, and those shortened here. */
    private static List<JournalEvent.ShortenedResult> shortened(ChatRequest full,
            ChatRequest sent, List<SavedResults.Partial> partials) {
        if (partials.isEmpty() && full == sent) {
            return List.of();
        }
        List<JournalEvent.ShortenedResult> shortened = new ArrayList<>();
        List<Part> before = full.messages().getLast().parts();
        List<Part> after = sent.messages().getLast().parts();
        for (int i = 0; i < before.size(); i++) {
            if (!(before.get(i) instanceof Part.ToolResult whole)) {
                continue;
            }
            String content = ((Part.ToolResult) after.get(i)).content();
            SavedResults.Partial partial = partial(partials, whole);
            if (partial != null && partial.isPreview()) {
                shortened.add(new JournalEvent.ShortenedResult(whole.callId(), whole.toolName(),
                        partial.saved().ref().size(), Excerpt.size(content),
                        partial.saved().ref().id()));
            } else if (!content.equals(whole.content())) {
                shortened.add(new JournalEvent.ShortenedResult(whole.callId(), whole.toolName(),
                        Excerpt.size(whole.content()), Excerpt.size(content), null));
            }
        }
        return shortened;
    }

    /** Divides the tokens between the parts of the request, by their length. */
    private List<JournalEvent.ContextSection> sections(
            ChatRequest request, Conversation conversation, long tokens) {
        int input = conversation.inputPosition();
        List<Message> messages = new ArrayList<>(request.messages());
        List<Message> summary = List.of();
        if (conversation.summary() != null) {
            Message first = messages.getFirst();
            summary = List.of(new Message(first.role(), first.parts().subList(0, 1)));
            messages.set(0, new Message(first.role(),
                    SegmentContent.partsWithoutSummary(conversation, 0, first)));
        }
        List<Message> later = messages.subList(input + 1, messages.size());
        List<String> names = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        String catalogue = agent.skillCatalogue();
        String instructions = request.instructions();
        add(names, sizes, INSTRUCTIONS, part(instructions.substring(
                0, instructions.length() - catalogue.length()), List.of(), List.of(), null));
        add(names, sizes, SKILLS, part(catalogue, List.of(), List.of(), null));
        List<ToolSpec> tools = new ArrayList<>(request.tools());
        request.toolAdditions().forEach(addition -> tools.addAll(addition.tools()));
        add(names, sizes, TOOLS, part("", List.of(), tools, null));
        add(names, sizes, OUTPUT_SCHEMA,
                part("", List.of(), List.of(), request.outputSchemaJson()));
        add(names, sizes, SUMMARY, part("", summary, List.of(), null));
        add(names, sizes, EARLIER_TURNS,
                part("", messages.subList(0, input), List.of(), null));
        add(names, sizes, INPUT,
                part("", messages.subList(input, input + 1), List.of(), null));
        add(names, sizes, MESSAGES, part("", later.stream()
                .filter(message -> message.role() != Message.Role.TOOL).toList(),
                List.of(), null));
        add(names, sizes, TOOL_RESULTS, part("", later.stream()
                .filter(message -> message.role() == Message.Role.TOOL).toList(),
                List.of(), null));
        long total = sizes.stream().mapToLong(Long::longValue).sum();
        List<JournalEvent.ContextSection> sections = new ArrayList<>();
        long sizeSoFar = 0;
        long tokensSoFar = 0;
        for (int i = 0; i < names.size(); i++) {
            sizeSoFar += sizes.get(i);
            // Rounding the running total makes the sections add up to all tokens.
            long upToHere = i == names.size() - 1
                    ? tokens
                    : Math.round((double) tokens * sizeSoFar / total);
            sections.add(new JournalEvent.ContextSection(names.get(i), upToHere - tokensSoFar));
            tokensSoFar = upToHere;
        }
        return sections;
    }

    private static void add(
            List<String> names, List<Long> sizes, String name, ChatRequest part) {
        long size = size(part);
        if (size > 0) {
            names.add(name);
            sizes.add(size);
        }
    }

    /**
     * The estimated tokens of a request. Most scripts other than Latin need more tokens for each
     * character than {@link ChatRequest#estimatedInputTokens} counts, which matters for a model
     * that can't count and hasn't reported anything yet.
     */
    private static long size(ChatRequest request) {
        long more = extraWeight(request.instructions());
        for (Message message : request.messages()) {
            for (Part part : message.parts()) {
                more += switch (part) {
                    case Part.Text text -> extraWeight(text.text());
                    case Part.Reasoning reasoning -> extraWeight(reasoning.text());
                    case Part.ToolCall call -> extraWeight(call.argumentsJson());
                    case Part.ToolResult result -> extraWeight(result.content());
                    case Part.Opaque opaque -> 0;
                };
            }
        }
        return request.estimatedInputTokens() + more / CHARACTERS_PER_TOKEN;
    }

    /** The estimated tokens of messages, before any correction. */
    static long size(List<Message> messages) {
        return size(part("", messages, List.of(), null));
    }

    /** The tokens of a call for each estimated token, for estimating the parts of it. */
    static double rate(Assembly assembly) {
        return Math.clamp((double) assembly.event().tokens()
                / Math.max(1, size(assembly.request())), 1, MAX_RATE);
    }

    /** How many Latin characters take as many tokens as this text. */
    private static long weight(String text) {
        return text.length() + extraWeight(text);
    }

    private static long extraWeight(String text) {
        long extra = 0;
        for (int i = 0; i < text.length(); i++) {
            extra += weight(text.charAt(i)) - 1;
        }
        return extra;
    }

    private static int weight(char character) {
        if (character < 0x80) {
            return 1;
        }
        // From here on are Chinese, Japanese and Korean, and the halves of emoji.
        return character < 0x2E80 ? 2 : 4;
    }

    private static ChatRequest part(String instructions, List<Message> messages,
            List<ToolSpec> tools, String outputSchemaJson) {
        return new ChatRequest(instructions, messages, tools, outputSchemaJson, 1);
    }

    /** The same request with other messages, and the tools that were added up to the last one. */
    private static ChatRequest with(ChatRequest request, List<Message> messages) {
        return new ChatRequest(request.instructions(), messages, request.tools(),
                request.outputSchemaJson(), request.maxOutputTokens(),
                request.toolAdditions().stream()
                        .filter(addition -> addition.afterMessage() <= messages.size())
                        .toList());
    }
}
