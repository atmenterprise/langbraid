// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.compaction;

import uk.appsthatmatter.langbraid.core.model.ModelException;

/**
 * Replaces the older part of a conversation by a summary when it gets close to the agent's context
 * budget, so that a run or conversation can go on for longer than the model's context window.
 *
 * <pre>{@code
 * Agent.builder("support").model(model)
 *         .compactor(Compactor.summarising())
 *         .build();
 * }</pre>
 *
 * <p><b>When.</b> Just before a model call that would use more than about 85% of the budget, if
 * there is enough to summarise to be worth a call, and in any case when the call wouldn't fit. At
 * that point every tool call has its result, so a call that waits for a decision, or whose outcome
 * is unknown, is never summarised.
 *
 * <p><b>What is kept.</b> The instructions and tools, the latest input in full, and the latest
 * steps with their tool calls and results together. Reasoning is left out of what is kept, because
 * providers can reject it after a summary. The journal and the run record keep everything.
 *
 * <p>If the next call still doesn't fit, or there is no usable summary, the run ends with
 * {@link uk.appsthatmatter.langbraid.core.run.Limit#CONTEXT}.
 *
 * <p><b>Conversations.</b> The next turn continues from the summary of the turn before it, if that
 * turn completed, and doesn't read the turns that the summary replaced.
 *
 * <p><b>Untrusted text.</b> A summary is written from everything in the conversation, including
 * tool results. {@link #summarising()} passes that on as data, and the summary is introduced as a
 * summary and not as a message from the user. That makes it harder for text in a tool result to
 * give instructions, but can't rule it out: a model can be misled by what it summarises, and the
 * summary no longer shows which tool each statement came from. So keep asking for approval of
 * tools with effects, which a summary can't change.
 */
@FunctionalInterface
public interface Compactor {

    /**
     * Writes the summary. Called on the run's thread, and again with the same conversation if the
     * process ends before the summary is saved. Answers from {@link Compaction#ask} are saved on
     * their own, so a compactor that asks the same again gets them without another model call.
     *
     * @return the summary, which is cut off after {@link Compaction#maxSummaryTokens}, or null if
     *     there is none
     * @throws ModelException if the model failed, which fails the run
     */
    String summarise(Compaction compaction) throws ModelException, InterruptedException;

    /**
     * Asks the agent's own model for a summary. The text that it is asked with comes from the
     * agent's {@link uk.appsthatmatter.langbraid.core.prompt.Prompts}. If the conversation is too
     * long for one call, it is summarised in parts, each together with the summary so far.
     *
     * <p>It always uses the agent's model, fallbacks included, because its price, window and data
     * handling are what the agent was set up for. To use another model, implement this interface
     * and call that model. Such a call doesn't count towards the run's limits, usage or cost.
     */
    static Compactor summarising() {
        return new SummarisingCompactor();
    }
}
