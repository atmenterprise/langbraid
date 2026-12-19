// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Message;

/** The messages of one run. It is only ever added to. */
final class Conversation {

    private final List<Message> messages = new ArrayList<>();

    /** Adds a message and returns its position. */
    int add(Message message) {
        messages.add(message);
        return messages.size() - 1;
    }

    int size() {
        return messages.size();
    }

    List<Message> messages() {
        return List.copyOf(messages);
    }
}
