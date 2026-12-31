// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import uk.appsthatmatter.langbraid.core.internal.journal.ConversationLog;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.ConversationId;

/**
 * Reads the conversations in a store.
 *
 * <pre>{@code
 * Conversation conversation = new Conversations(store).read(id).orElseThrow();
 * RunId latest = conversation.turns().getLast().run();
 * }</pre>
 */
public final class Conversations {

    private final RunStore store;

    public Conversations(RunStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * Returns the conversation, or nothing if it has no turns. This doesn't check who asks: use
     * {@link Conversation#belongsTo} before showing it to anyone.
     */
    public Optional<Conversation> read(ConversationId id) {
        Objects.requireNonNull(id, "id");
        List<ConversationLog.Turn> logged = ConversationLog.turns(store, id);
        if (logged.isEmpty()) {
            return Optional.empty();
        }
        List<ConversationTurn> turns = new ArrayList<>();
        for (ConversationLog.Turn turn : logged) {
            // The log can lack the start of a run whose process ended just after saving it.
            boolean started = turn.started()
                    || ConversationLog.isTurnOf(id, store.read(turn.run()));
            turns.add(new ConversationTurn(turn.run(), turn.agentName(), turn.at(), started));
        }
        ConversationLog.Turn first = logged.getFirst();
        return Optional.of(new Conversation(id, first.user(), first.tenant(), turns));
    }
}
