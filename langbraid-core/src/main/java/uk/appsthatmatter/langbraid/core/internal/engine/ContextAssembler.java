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
    static final String TOOLS = "tools";
    static final String OUTPUT_SCHEMA = "output_schema";
    /** The latest thing that the user said. */
    static final String INPUT = "input";
    private static final String EARLIER_TURNS = "earlier_turns";
    private static final String MESSAGES = "messages";
    private static final String TOOL_RESULTS = "tool_results";

    /** As {@link ChatRequest#estimatedInputTokens} counts. */
    private static final int CHARACTERS_PER_TOKEN = 4;
    /** From this part of the budget on, an estimate isn't good enough. */
    private static final double NEAR = 0.8;
    /** So far over the budget, results are shortened before anything is counted. */
    private static final int FAR_OVER = 2;
    /** Shortened results aim a little below the budget, because estimates can be low. */
    private static final double TARGET = 0.9;
    private static final int MAX_TRIES = 3;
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
    private JournalEvent.ContextAssembled decided;

    ContextAssembler(AgentDefinition<?> agent, RunScope run, ContextBudget budget) {
        this.agent = agent;
        this.run = run;
        this.budget = budget;
    }

    /**
     * What the provider said about an earlier call of the run.
     *
     * @param messageCount how many of the run's own messages the call sent
     */
    record Reported(int messageCount, long inputTokens) {}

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
            long needed = 0;
            for (JournalEvent.ContextSection section : event.sections()) {
                needed += switch (section.name()) {
                    case INSTRUCTIONS, TOOLS, OUTPUT_SCHEMA, INPUT -> section.tokens();
                    default -> 0;
                };
            }
            return needed <= event.budget();
        }

        JournalEvent.ContextAssembled eventFor(String callId) {
            return new JournalEvent.ContextAssembled(callId, event.tokens(), event.counted(),
                    event.budget(), event.sections(), event.shortened());
        }
    }

    /**
     * Continues from what the journal says, so that a resumed run decides as it did before.
     *
     * @param lastReport what the provider said about the latest answered call, or null
     * @param unanswered what was decided for a call that was started but not answered, which is
     *     made again, or null
     */
    void continueFrom(Reported lastReport, JournalEvent.ContextAssembled unanswered) {
        reported = lastReport;
        decided = unanswered;
    }

    /** Remembers how many tokens a call really had, to correct the next estimates. */
    void answered(int messageCount, long inputTokens, boolean changedByInterceptor) {
        reported = reported(messageCount, inputTokens, changedByInterceptor);
    }

    /** Returns null if the count says nothing about the messages that the run has. */
    static Reported reported(
            int messageCount, long inputTokens, boolean changedByInterceptor) {
        return changedByInterceptor || inputTokens <= 0
                ? null
                : new Reported(messageCount, inputTokens);
    }

    /**
     * Decides what to send.
     *
     * @param request the next request, with everything in full
     * @param earlier how many of its messages are from earlier turns
     * @param unsent whether the last message has never been sent, so that it can be shortened
     * @param saved the results in the last message that were already replaced by a preview
     */
    Assembly assemble(ChatRequest request, int earlier, boolean unsent,
            List<JournalEvent.ShortenedResult> saved) {
        if (!budget.recorded()) {
            return new Assembly(request, null);
        }
        JournalEvent.ContextAssembled before = decided;
        decided = null;
        if (before != null && !unsent && Objects.equals(before.budget(), budget.tokens())) {
            return new Assembly(request, before);
        }
        boolean canShorten = unsent
                && request.messages().getLast().role() == Message.Role.TOOL;
        Scale scale = scale(request, earlier);
        ChatRequest current = request;
        for (int tries = 1; ; tries++) {
            long size = current.estimatedInputTokens();
            long tokens = scale.tokens(size);
            boolean counted = false;
            if (isNear(tokens) && !(canShorten && tries == 1 && isFarOver(tokens))) {
                OptionalLong count = count(current);
                if (count.isPresent()) {
                    tokens = count.getAsLong();
                    counted = true;
                    scale = new Scale(size, tokens, 1, Math.min(1, (double) tokens / size));
                }
            }
            if (budget.tokens() != null && tokens > budget.tokens()
                    && canShorten && tries < MAX_TRIES) {
                ChatRequest shorter = shorten(request, current, scale);
                if (shorter != null) {
                    current = shorter;
                    continue;
                }
            }
            return new Assembly(current, new JournalEvent.ContextAssembled(null, tokens, counted,
                    budget.tokens(), sections(current, earlier, tokens),
                    shortened(request, current, saved)));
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
            return new Scale(0, 0, 1, 1);
        }
        long size = with(request, request.messages().subList(
                0, earlier + reported.messageCount())).estimatedInputTokens();
        // Less than half of the estimate is not believable, so the budget would be no protection.
        long known = Math.max(reported.inputTokens(), size / 2);
        double rate = size < MIN_MEASURED_TOKENS
                ? 1
                : Math.clamp((double) known / size, 1, MAX_RATE);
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
    private ChatRequest shorten(ChatRequest full, ChatRequest current, Scale scale) {
        Message results = full.messages().getLast();
        List<Message> others = full.messages().subList(0, full.messages().size() - 1);
        long room = scale.sizeFor((long) (budget.tokens() * TARGET))
                - with(full, others).estimatedInputTokens();
        int longest = longestResult(results, Math.max(0, room) * CHARACTERS_PER_TOKEN);
        List<Part> parts = new ArrayList<>();
        for (Part part : results.parts()) {
            parts.add(part instanceof Part.ToolResult result
                            && result.content().length() > longest
                    ? shorten(result, longest)
                    : part);
        }
        List<Message> messages = new ArrayList<>(others);
        messages.add(new Message(results.role(), parts));
        ChatRequest shorter = with(full, messages);
        return shorter.estimatedInputTokens() < current.estimatedInputTokens() ? shorter : null;
    }

    /** How long each result may be, so that short ones stay whole and long ones share the rest. */
    private static int longestResult(Message results, long characters) {
        List<Integer> lengths = results.parts().stream()
                .filter(Part.ToolResult.class::isInstance)
                .map(part -> ((Part.ToolResult) part).content().length())
                .sorted()
                .toList();
        long left = characters;
        for (int i = 0; i < lengths.size(); i++) {
            long share = left / (lengths.size() - i);
            if (lengths.get(i) > share) {
                return (int) Math.max(MIN_RESULT_CHARACTERS, share);
            }
            left -= lengths.get(i);
        }
        return Integer.MAX_VALUE;
    }

    private Part.ToolResult shorten(Part.ToolResult result, int longest) {
        String content = result.content();
        long size = Excerpt.size(content);
        int note = agent.prompts().resultShortened(result.toolName(), size, size, "").length();
        int shown = Math.max(MIN_SHOWN_CHARACTERS, longest - note);
        if (shown < content.length() && Character.isSurrogatePair(
                content.charAt(shown - 1), content.charAt(shown))) {
            shown--;
        }
        String start = content.substring(0, Math.min(shown, content.length()));
        return new Part.ToolResult(result.callId(), result.toolName(),
                agent.prompts().resultShortened(
                        result.toolName(), Excerpt.size(start), size, start),
                result.error());
    }

    /** What the model gets only in part: results that were saved, and those shortened here. */
    private static List<JournalEvent.ShortenedResult> shortened(ChatRequest full,
            ChatRequest sent, List<JournalEvent.ShortenedResult> saved) {
        if (saved.isEmpty() && full == sent) {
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
            JournalEvent.ShortenedResult preview = saved.stream()
                    .filter(each -> each.toolCallId().equals(whole.callId()))
                    .findFirst().orElse(null);
            if (preview != null) {
                shortened.add(new JournalEvent.ShortenedResult(whole.callId(), whole.toolName(),
                        preview.size(), Excerpt.size(content), preview.contentId()));
            } else if (!content.equals(whole.content())) {
                shortened.add(new JournalEvent.ShortenedResult(whole.callId(), whole.toolName(),
                        Excerpt.size(whole.content()), Excerpt.size(content), null));
            }
        }
        return shortened;
    }

    /** Divides the tokens between the parts of the request, by their length. */
    private static List<JournalEvent.ContextSection> sections(
            ChatRequest request, int earlier, long tokens) {
        List<Message> own = request.messages().subList(earlier, request.messages().size());
        List<Message> later = own.subList(1, own.size());
        List<String> names = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        add(names, sizes, INSTRUCTIONS, part(request.instructions(), List.of(), List.of(), null));
        add(names, sizes, TOOLS, part("", List.of(), request.tools(), null));
        add(names, sizes, OUTPUT_SCHEMA,
                part("", List.of(), List.of(), request.outputSchemaJson()));
        add(names, sizes, EARLIER_TURNS,
                part("", request.messages().subList(0, earlier), List.of(), null));
        add(names, sizes, INPUT, part("", own.subList(0, 1), List.of(), null));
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
        long size = part.estimatedInputTokens();
        if (size > 0) {
            names.add(name);
            sizes.add(size);
        }
    }

    private static ChatRequest part(String instructions, List<Message> messages,
            List<ToolSpec> tools, String outputSchemaJson) {
        return new ChatRequest(instructions, messages, tools, outputSchemaJson, 1);
    }

    private static ChatRequest with(ChatRequest request, List<Message> messages) {
        return new ChatRequest(request.instructions(), messages, request.tools(),
                request.outputSchemaJson(), request.maxOutputTokens());
    }
}
