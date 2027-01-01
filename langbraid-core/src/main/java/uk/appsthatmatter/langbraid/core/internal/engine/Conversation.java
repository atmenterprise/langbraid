// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;

/**
 * The messages that one run sends to its model: those of the conversation's earlier turns, if it
 * has any, and then the run's own. It is only ever added to, until a new segment replaces all of
 * it. Sizes count only the run's own messages in the current segment.
 */
final class Conversation {

    private List<Message> earlier = List.of();
    private final List<Message> messages = new ArrayList<>();
    private JournalEvent.Summary summary;
    private int input;
    private int first;

    /**
     * Sets the messages of earlier turns, before the first request.
     *
     * @param summary what the first of them starts with, or null
     */
    void startAfter(List<Message> earlierTurns, JournalEvent.Summary summary) {
        earlier = List.copyOf(earlierTurns);
        this.summary = summary;
    }

    /**
     * Replaces everything.
     *
     * @param firstMessage how many messages the run had added before this segment
     */
    void startSegment(SegmentContent content, int firstMessage) {
        earlier = content.earlier();
        messages.clear();
        messages.addAll(content.own());
        summary = content.summary();
        input = content.input();
        first = firstMessage;
    }

    /** Adds a message and returns its position among all messages that the run added. */
    int add(Message message) {
        messages.add(message);
        return position(messages.size() - 1);
    }

    /** The position, among all messages that the run added, of one in this segment. */
    int position(int index) {
        return first + index;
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

    /** How many messages the run had added before this segment. */
    int first() {
        return first;
    }

    /** Where in {@link #messages} the latest input is, which a summary never replaces. */
    int inputPosition() {
        return earlier.size() + input;
    }

    /** What the first message starts with, or null if nothing was summarised. */
    JournalEvent.Summary summary() {
        return summary;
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
