// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * A conversation can't take a new turn, because its latest one hasn't finished. Nothing was
 * written.
 *
 * <p>If that turn's run {@linkplain #isPaused() is paused}, resume it with decisions. If not, it
 * is still running, or its process ended. The store can't tell which, so the application resumes
 * the run if it knows that the process ended.
 *
 * <p>To give the turn up instead, whether it is paused or its process ended, resume it with a
 * {@code Cancellation} that is already cancelled. The run ends as cancelled, and the conversation
 * goes on without it.
 */
public final class ConversationBusyException extends ConflictException {

    private static final long serialVersionUID = 1L;

    private final String conversation;
    private final String run;
    private final boolean paused;

    public ConversationBusyException(ConversationId conversation, RunId run, boolean paused) {
        super("Conversation " + conversation + " can't take a new turn yet: " + (paused
                ? "run " + run + " is waiting for a decision. Resume it first."
                : "run " + run + " is still running, or its process ended. Resume it if its"
                        + " process ended."));
        this.conversation = conversation.value();
        this.run = run.value();
        this.paused = paused;
    }

    public ConversationId conversation() {
        return new ConversationId(conversation);
    }

    /** The run that has to finish first. */
    public RunId run() {
        return new RunId(run);
    }

    /** Whether the run waits for a decision. */
    public boolean isPaused() {
        return paused;
    }
}
