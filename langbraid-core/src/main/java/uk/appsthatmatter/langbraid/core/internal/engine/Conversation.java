// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * The messages that one run sends to its model: those of the conversation's earlier turns, if it
 * has any, and then the run's own. It is only ever added to, until a new segment replaces all of
 * it. Sizes count only the run's own messages in the current segment.
 *
 * <p>It also has the tools that were added to those of the agent's definition, either from its
 * start or after one of its messages. A new segment has all of them from its start.
 */
final class Conversation {

    private List<Message> earlier = List.of();
    private final List<Message> messages = new ArrayList<>();
    private JournalEvent.Summary summary;
    private int input;
    private int first;
    private List<ToolSpec> firstTools = List.of();
    private final List<ToolAddition> laterTools = new ArrayList<>();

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
        if (!laterTools.isEmpty()) {
            List<ToolSpec> all = new ArrayList<>(firstTools);
            laterTools.forEach(addition -> all.addAll(addition.tools()));
            startWithTools(all);
        }
    }

    /**
     * Sets all added tools, which are then sent from the start. Nothing must have been sent yet.
     */
    void startWithTools(List<ToolSpec> tools) {
        firstTools = List.copyOf(tools);
        laterTools.clear();
    }

    /** Adds tools after the messages so far. */
    void addTools(List<ToolSpec> tools) {
        addTools(new ToolAddition(earlier.size() + messages.size(), tools));
    }

    /**
     * Adds tools where they were added before, without those that are already there. A run that
     * changed its model before the first answer can have added tools that an earlier turn has.
     */
    void addTools(ToolAddition addition) {
        Set<String> names = addedToolNames();
        List<ToolSpec> missing = addition.tools().stream()
                .filter(tool -> !names.contains(tool.name())).toList();
        if (!missing.isEmpty()) {
            laterTools.add(new ToolAddition(addition.afterMessage(), missing));
        }
    }

    /** The added tools that are sent from the start, after those of the agent's definition. */
    List<ToolSpec> firstTools() {
        return firstTools;
    }

    /** The tools that were added later, by their position in {@link #messages}. */
    List<ToolAddition> laterTools() {
        return List.copyOf(laterTools);
    }

    /** The names of all added tools. */
    Set<String> addedToolNames() {
        Set<String> names = new HashSet<>();
        firstTools.forEach(tool -> names.add(tool.name()));
        laterTools.forEach(addition -> addition.tools().forEach(tool -> names.add(tool.name())));
        return names;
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
