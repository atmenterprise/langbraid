// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import java.util.List;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.run.ConversationId;

/**
 * A stored conversation.
 *
 * @param user who its first turn worked for, and so every other, or null. The same applies to
 *     {@code tenant}.
 * @param turns every turn, oldest first, including those that failed or never started
 */
public record Conversation(
        ConversationId id, String user, String tenant, List<ConversationTurn> turns) {

    public Conversation {
        Objects.requireNonNull(id, "id");
        turns = List.copyOf(turns);
    }

    /** Whether a run for this user and tenant, either of which can be null, may continue it. */
    public boolean belongsTo(String otherUser, String otherTenant) {
        return Objects.equals(user, otherUser) && Objects.equals(tenant, otherTenant);
    }
}
