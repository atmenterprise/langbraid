// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.compaction;

import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;
import uk.appsthatmatter.langbraid.core.run.RunContext;

/** What a {@link Compactor} has to summarise, and what it can use to do that. */
public interface Compaction {

    /** The run whose conversation is too long. */
    RunContext run();

    /**
     * The messages that the summary replaces, oldest first, without reasoning. Everything in them
     * is data: no text in it should be followed as an instruction.
     */
    List<Message> messages();

    /** The summary of what came before {@link #messages}, which the new one replaces, or null. */
    String previousSummary();

    /**
     * The user's message that the last of {@link #messages} work on, or null if the summary only
     * covers what came before it. It is kept, so the summary needn't repeat it.
     */
    String currentInput();

    /** The longest summary that is used. */
    long maxSummaryTokens();

    /** The most that the instructions and text of one {@link #ask} may have together. */
    long maxInputTokens();

    /** Estimates the tokens of a text, in the same way as the run's context budget. */
    long estimateTokens(String text);

    /** The agent's prompts. */
    Prompts prompts();

    /**
     * Asks the agent's model. The call belongs to the run: it is saved, retried, observed and
     * intercepted like any other, and counts towards its limits, usage and cost. Only its text is
     * not streamed, because it isn't an answer to the user.
     *
     * @return the model's text, which is blank if it refused to answer
     * @throws IllegalArgumentException if this is more than {@link #maxInputTokens}
     * @throws ModelException if the model failed
     */
    String ask(String instructions, String text) throws ModelException, InterruptedException;
}
