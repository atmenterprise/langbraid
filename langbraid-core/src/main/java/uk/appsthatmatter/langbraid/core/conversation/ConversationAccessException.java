// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import uk.appsthatmatter.langbraid.core.run.ConversationId;

/**
 * A run for one user or tenant tried to continue a conversation that belongs to another. Nothing
 * was written. The message doesn't say who the conversation belongs to.
 */
public final class ConversationAccessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String conversation;

    public ConversationAccessException(ConversationId conversation) {
        super("Conversation " + conversation + " belongs to another user or tenant");
        this.conversation = conversation.value();
    }

    public ConversationId conversation() {
        return new ConversationId(conversation);
    }
}
