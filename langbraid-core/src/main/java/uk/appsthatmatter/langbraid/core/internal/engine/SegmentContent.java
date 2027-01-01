// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.prompt.Prompts;

/**
 * The messages that a new segment starts with. They have no reasoning and nothing else that only
 * one provider understands, because providers reject what they wrote for another conversation.
 *
 * @param earlier messages of earlier turns, which the run didn't summarise
 * @param own the other messages
 * @param input where in {@code own} the run's latest input is
 * @param summary what the first message of all starts with, or null
 */
record SegmentContent(List<Message> earlier, List<Message> own, int input,
        JournalEvent.Summary summary) {

    /** Everything to send, oldest first. */
    List<Message> messages() {
        List<Message> all = new ArrayList<>(earlier);
        all.addAll(own);
        return all;
    }

    /** Everything that was sent so far, without a summary. */
    static SegmentContent all(Conversation conversation) {
        List<Message> messages = conversation.messages();
        List<Message> earlier = new ArrayList<>();
        addNeutral(earlier, messages.subList(0, conversation.earlierSize()));
        List<Message> own = new ArrayList<>();
        addNeutral(own, messages.subList(
                conversation.earlierSize(), conversation.inputPosition()));
        int input = addFromInput(own, conversation);
        return new SegmentContent(earlier, own, input, conversation.summary());
    }

    /**
     * A summary, then the latest input if it is before {@code keptFrom}, and then every message
     * from there on. The summary shares the first user message, because some models refuse two
     * in a row.
     *
     * @param keptFrom the position of the first message to keep
     * @param loadedSkills the skills that were loaded. The model is told to load those again
     *     whose instructions aren't kept.
     */
    static SegmentContent summarised(
            Conversation conversation, int keptFrom, JournalEvent.Summary summary,
            List<String> loadedSkills, Prompts prompts) {
        List<Message> messages = conversation.messages();
        int input = conversation.inputPosition();
        boolean moved = input < keptFrom;
        Message first = messages.get(moved ? input : keptFrom);
        List<Part> parts = new ArrayList<>();
        List<String> lost = new ArrayList<>(loadedSkills);
        lost.removeAll(skillsReadIn(messages.subList(keptFrom, messages.size())));
        // One part, because what the first message starts with is replaced as a whole.
        parts.add(new Part.Text(prompts.conversationSummary(summary.text())
                + (lost.isEmpty() ? "" : prompts.skillsSummarised(lost))));
        parts.addAll(partsWithoutSummary(conversation, moved ? input : keptFrom, first));
        List<Message> own = new ArrayList<>();
        own.add(new Message(Message.Role.USER, parts));
        if (moved || input == keptFrom) {
            addNeutral(own, messages.subList(moved ? keptFrom : keptFrom + 1, messages.size()));
            return new SegmentContent(List.of(), own, 0, summary);
        }
        addNeutral(own, messages.subList(keptFrom + 1, input));
        int position = addFromInput(own, conversation);
        return new SegmentContent(List.of(), own, position, summary);
    }

    /** The skills whose instructions are in these messages. */
    private static Set<String> skillsReadIn(List<Message> messages) {
        Map<String, String> asked = new HashMap<>();
        Set<String> read = new HashSet<>();
        for (Message message : messages) {
            for (Part part : message.parts()) {
                if (part instanceof Part.ToolCall call) {
                    asked.put(call.id(), LoadSkillTool.skillAskedFor(call));
                } else if (part instanceof Part.ToolResult result && !result.error()) {
                    read.add(asked.get(result.callId()));
                }
            }
        }
        return read;
    }

    /** Adds the latest input and all after it, and returns where the input is. */
    private static int addFromInput(List<Message> own, Conversation conversation) {
        List<Message> messages = conversation.messages();
        int input = conversation.inputPosition();
        addNeutral(own, messages.subList(input, input + 1));
        int position = own.size() - 1;
        addNeutral(own, messages.subList(input + 1, messages.size()));
        return position;
    }

    /** The parts of the message at a position, without the summary that the first starts with. */
    static List<Part> partsWithoutSummary(
            Conversation conversation, int position, Message message) {
        return position == 0 && conversation.summary() != null
                ? message.parts().subList(1, message.parts().size())
                : message.parts();
    }

    /**
     * Adds messages without reasoning. One that says nothing then is left out, and the user
     * messages around it become one, because some models refuse two in a row.
     */
    private static void addNeutral(List<Message> to, List<Message> messages) {
        for (Message message : messages) {
            Message neutral = NeutralMessages.withoutReasoning(message);
            if (NeutralMessages.saysNothing(neutral)) {
                continue;
            }
            if (neutral.role() == Message.Role.USER && !to.isEmpty()
                    && to.getLast().role() == Message.Role.USER) {
                List<Part> parts = new ArrayList<>(to.removeLast().parts());
                parts.addAll(neutral.parts());
                to.add(new Message(Message.Role.USER, parts));
            } else {
                to.add(neutral);
            }
        }
    }
}
