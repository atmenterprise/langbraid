// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * A conversation can't continue, because the store no longer has the run of an earlier turn, or
 * the conversation is being deleted. It would otherwise go on without part of what was said.
 * Delete a conversation's runs only together with the conversation, with
 * {@link Conversations#delete}.
 */
public final class MissingTurnException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final String conversation;
    private final String run;

    public MissingTurnException(ConversationId conversation, RunId run) {
        super("Conversation " + conversation + " can't continue: run " + run
                + ", which was one of its turns, was deleted or is being deleted");
        this.conversation = conversation.value();
        this.run = run.value();
    }

    public ConversationId conversation() {
        return new ConversationId(conversation);
    }

    /** The run that is gone, or about to be. */
    public RunId run() {
        return new RunId(run);
    }
}
