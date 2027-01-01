// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;

/**
 * The messages of one run, after those of the conversation's earlier turns if it has any. It is
 * only ever added to. Positions and sizes count only the run's own messages.
 */
final class Conversation {

    private List<Message> earlier = List.of();
    private final List<Message> messages = new ArrayList<>();

    /** Sets the messages of earlier turns, before the first request. */
    void startAfter(List<Message> earlierTurns) {
        earlier = List.copyOf(earlierTurns);
    }

    /** Adds a message and returns its position. */
    int add(Message message) {
        messages.add(message);
        return messages.size() - 1;
    }

    /** Changes the last message, which must not have been sent yet. */
    void replaceUnsent(Message message) {
        messages.set(messages.size() - 1, message);
    }

    int size() {
        return messages.size();
    }

    int earlierSize() {
        return earlier.size();
    }

    /** Everything to send, oldest first. */
    List<Message> messages() {
        if (earlier.isEmpty()) {
            return List.copyOf(messages);
        }
        List<Message> all = new ArrayList<>(earlier.size() + messages.size());
        all.addAll(earlier);
        all.addAll(messages);
        return List.copyOf(all);
    }
}
