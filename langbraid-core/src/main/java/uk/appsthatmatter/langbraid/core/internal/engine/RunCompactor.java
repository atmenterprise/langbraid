// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import uk.appsthatmatter.langbraid.core.compaction.Compaction;
import uk.appsthatmatter.langbraid.core.compaction.Compactor;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.RunContext;

/**
 * Chooses what to summarise, and asks the agent's {@link Compactor} to do it. Each answer is saved
 * with the plan that it belongs to. A resumed run goes on with that plan, and asks the model only
 * for what isn't saved.
 */
final class RunCompactor {

    /** A model call must save at least this part of what the history may take. */
    private static final int WORTHWHILE_PART = 8;
    /** The summary and the latest steps each get one such part, so half of it is free after. */
    private static final int KEPT_PART = 4;
    /** With less room than this a summary can't say anything. */
    private static final long MIN_SUMMARY_TOKENS = 25;
    /** An estimate can be too low, so a summarising call stays below the budget. */
    private static final double SAFE = 0.8;

    private final AgentDefinition<?> agent;
    private final RunScope run;
    private final ModelCaller caller;
    private JournalEvent.Summarising saved;
    private final List<RunHistory.Summarised> answers = new ArrayList<>();

    RunCompactor(AgentDefinition<?> agent, RunScope run, ModelCaller caller) {
        this.agent = agent;
        this.run = run;
        this.caller = caller;
    }

    /**
     * What to do about a conversation that is too long.
     *
     * @param keptFrom the position of the first message to keep, apart from the latest input
     * @param rate tokens for each estimated token
     */
    record Plan(int keptFrom, long maxInputTokens, long maxSummaryTokens, double rate,
            long budget) {}

    /** @param calls the model calls that wrote it */
    record Result(SegmentContent content, List<String> calls) {}

    /** Continues what an earlier process started, if it did. */
    void resume(RunHistory history) {
        saved = history.summarising(agent.model().info(), ContextBudget.of(agent).tokens());
        answers.addAll(history.summarised());
    }

    boolean isUnfinished() {
        return saved != null;
    }

    /**
     * Plans a summary, or returns null if there is nothing to summarise, or no room for a summary.
     *
     * @param full what would be sent without one
     * @param mustFit whether it is needed, however little it saves
     */
    Plan plan(Conversation conversation, ContextAssembler.Assembly full, boolean mustFit) {
        if (saved != null) {
            return new Plan(saved.keptFrom(), saved.maxInputTokens(), saved.maxSummaryTokens(),
                    saved.rate(), saved.budget());
        }
        long budget = full.event().budget();
        long left = budget - full.tokensWithoutHistory();
        long share = left / KEPT_PART;
        if (share < MIN_SUMMARY_TOKENS) {
            return null;
        }
        List<Message> messages = conversation.messages();
        int input = conversation.inputPosition();
        double rate = ContextAssembler.rate(full);
        int keptFrom = -1;
        // Something other than the input must be left to summarise.
        int earliest = input == 0 ? 2 : 1;
        for (int i = messages.size() - 1; i >= earliest; i--) {
            if (!canStartAt(messages.get(i), i, input)) {
                continue;
            }
            long kept = tokens(ContextAssembler.size(messages.subList(i, messages.size())), rate)
                    - (i <= input
                            ? tokens(ContextAssembler.size(List.of(messages.get(input))), rate)
                            : 0);
            if (keptFrom > 0 && kept > share) {
                break;
            }
            keptFrom = i;
        }
        if (keptFrom < 0) {
            return null;
        }
        List<Message> replaced = new ArrayList<>(replaced(conversation, keptFrom));
        if (conversation.summary() != null) {
            replaced.add(introduced(conversation.summary().text()));
        }
        long saving = tokens(ContextAssembler.size(replaced), rate)
                - tokens(ContextAssembler.size(List.of(introduced(""))), rate) - share;
        if (!mustFit && saving < left / WORTHWHILE_PART) {
            return null;
        }
        return new Plan(keptFrom, (long) (budget * SAFE), share, rate, budget);
    }

    private Message introduced(String summary) {
        return Message.user(agent.prompts().conversationSummary(summary));
    }

    /**
     * Whether everything before a message can go. A model's message stays with the results of its
     * calls. Before the latest input, what is kept must start with a user message, which the
     * summary joins.
     */
    private static boolean canStartAt(Message message, int position, int input) {
        return message.role()
                == (position > input ? Message.Role.ASSISTANT : Message.Role.USER);
    }

    /** What a summary replaces: what is before {@code keptFrom}, except the latest input. */
    private static List<Message> replaced(Conversation conversation, int keptFrom) {
        List<Message> messages = conversation.messages();
        List<Message> replaced = new ArrayList<>();
        for (int i = 0; i < keptFrom; i++) {
            if (i == conversation.inputPosition()) {
                continue;
            }
            Message message = messages.get(i);
            Message neutral = NeutralMessages.withoutReasoning(new Message(message.role(),
                    SegmentContent.partsWithoutSummary(conversation, i, message)));
            if (!neutral.parts().isEmpty()) {
                replaced.add(neutral);
            }
        }
        return replaced;
    }

    /**
     * Writes the summary.
     *
     * @param causes what led to the next model call
     * @return null if there is no usable summary
     */
    Result compact(Conversation conversation, Plan plan, List<String> causes)
            throws ModelException, InterruptedException {
        Asking asking = new Asking(conversation, plan, causes);
        String text = summarise(asking);
        saved = null;
        answers.clear();
        if (text == null || text.isBlank()) {
            return null;
        }
        String summary = text;
        while (asking.estimateTokens(summary) > plan.maxSummaryTokens()) {
            summary = Excerpt.of(summary, Excerpt.size(summary) * 9 / 10).text();
        }
        return new Result(SegmentContent.summarised(conversation, plan.keptFrom(),
                new JournalEvent.Summary(summary, asking.tools),
                run.skills().names(), agent.prompts()),
                List.copyOf(asking.calls));
    }

    /** An application's own compactor can wait for anything, and must stop with the run. */
    private String summarise(Compaction compaction) throws ModelException, InterruptedException {
        InterruptedException[] interrupted = new InterruptedException[1];
        String text = Interruptible.run(run.cancellation(), () -> {
            try {
                return agent.compactor().summarise(compaction);
            } catch (InterruptedException e) {
                interrupted[0] = e;
                return null;
            }
        });
        run.control().checkStopped();
        if (interrupted[0] != null) {
            throw interrupted[0];
        }
        return text;
    }

    private static long tokens(long size, double rate) {
        return (long) Math.ceil(size * rate);
    }

    private final class Asking implements Compaction {

        private final Plan plan;
        private final List<String> causes;
        private final List<Message> messages;
        private final String previousSummary;
        private final String currentInput;
        /** The tools whose content the messages or the previous summary can have. */
        private final List<String> tools;
        private final List<String> calls = new ArrayList<>();

        Asking(Conversation conversation, Plan plan, List<String> causes) {
            this.plan = plan;
            this.causes = causes;
            messages = List.copyOf(replaced(conversation, plan.keptFrom()));
            previousSummary =
                    conversation.summary() == null ? null : conversation.summary().text();
            int input = conversation.inputPosition();
            currentInput = plan.keptFrom() <= input
                    ? null
                    : new Message(Message.Role.USER, SegmentContent.partsWithoutSummary(
                            conversation, input, conversation.messages().get(input))).text();
            Set<String> names = new TreeSet<>(
                    conversation.summary() == null ? List.of() : conversation.summary().tools());
            for (Message message : messages) {
                for (Part part : message.parts()) {
                    if (part instanceof Part.ToolCall call) {
                        names.add(call.name());
                    } else if (part instanceof Part.ToolResult result) {
                        names.add(result.toolName());
                    }
                }
            }
            if (names.contains(ContextPolicy.READ_RESULT)) {
                names.addAll(run.results().tools());
            }
            tools = List.copyOf(names);
        }

        @Override
        public RunContext run() {
            return run;
        }

        @Override
        public List<Message> messages() {
            return messages;
        }

        @Override
        public String previousSummary() {
            return previousSummary;
        }

        @Override
        public String currentInput() {
            return currentInput;
        }

        @Override
        public long maxSummaryTokens() {
            return plan.maxSummaryTokens();
        }

        @Override
        public long maxInputTokens() {
            return plan.maxInputTokens();
        }

        @Override
        public long estimateTokens(String text) {
            return tokens(ContextAssembler.size(List.of(Message.user(text))), plan.rate());
        }

        @Override
        public Prompts prompts() {
            return agent.prompts();
        }

        @Override
        public String ask(String instructions, String text)
                throws ModelException, InterruptedException {
            long instructionTokens = estimateTokens(instructions);
            long tokens = instructionTokens + estimateTokens(text);
            if (tokens > plan.maxInputTokens()) {
                throw new IllegalArgumentException("About " + tokens + " tokens are more than the "
                        + plan.maxInputTokens() + " that a summarising call may send");
            }
            ChatRequest request = new ChatRequest(instructions, List.of(Message.user(text)),
                    List.of(), null, agent.maxOutputTokens());
            for (RunHistory.Summarised answer : answers) {
                if (answer.request().equals(request)) {
                    answers.remove(answer);
                    calls.add(answer.callId());
                    return text(answer.response());
                }
            }
            return text(call(request, instructionTokens, tokens));
        }

        private ChatResponse call(ChatRequest request, long instructionTokens, long tokens)
                throws ModelException, InterruptedException {
            run.control().checkStopped();
            run.control().checkTokens();
            CallScope call = run.newCall();
            ModelInfo model = agent.model().info();
            // Not through AgentRun.append: a message that isn't saved yet goes in the segment.
            run.journal().append(List.of(
                    new JournalEvent.ModelCallStarted(call.callId(),
                            calls.isEmpty() ? causes : List.of(calls.getLast()),
                            model.provider(), model.model(), 0, null, null,
                            new JournalEvent.Summarising(request, tools, plan.keptFrom(),
                                    plan.maxInputTokens(), plan.maxSummaryTokens(),
                                    plan.rate(), plan.budget())),
                    new JournalEvent.ContextAssembled(call.callId(), tokens, false,
                            ContextBudget.of(agent).tokens(), List.of(
                                    new JournalEvent.ContextSection(
                                            ContextAssembler.INSTRUCTIONS, instructionTokens),
                                    new JournalEvent.ContextSection(
                                            ContextAssembler.SUMMARISED,
                                            tokens - instructionTokens)),
                            List.of())));
            // Held back and never completed, because it isn't an answer to the user.
            ModelCaller.Answer answer = caller.call(
                    request, call, new ModelOutput(run.events(), call.callId(), true));
            run.journal().append(new JournalEvent.ModelCallFinished(
                    call.callId(), answer.response(), answer.cost()));
            calls.add(call.callId());
            return answer.response();
        }

        /** What was cut off at the output limit can still be used. */
        private static String text(ChatResponse response) {
            return response.stopReason() == StopReason.COMPLETE
                    || response.stopReason() == StopReason.MAX_TOKENS
                    ? response.message().text()
                    : "";
        }
    }
}
