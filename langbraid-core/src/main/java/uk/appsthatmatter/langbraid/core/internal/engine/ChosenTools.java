// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * The tools that a run's selector chose, or its model found. They are only offered just before
 * the next model call, so a call in the same response as the search can't use them yet.
 */
final class ChosenTools {

    private Toolbox tools;
    private final Set<String> chosen = new HashSet<>();
    /** What calls that haven't finished have found, by call ID. */
    private final Map<String, List<String>> found = new HashMap<>();

    /** Sets what can be chosen. The toolbox must not change while tools run. */
    synchronized void from(Toolbox value) {
        tools = value;
    }

    /** Every tool that can be chosen, also if it was. */
    synchronized List<ToolSpec> selectable() {
        return tools == null ? List.of() : tools.selectable();
    }

    synchronized void add(Collection<String> names) {
        chosen.addAll(names);
    }

    /** A call found these tools. That only counts once the model gets its result. */
    synchronized void found(String callId, List<String> names) {
        found.put(callId, names.stream().filter(name -> tools.find(name) == null).toList());
    }

    /** What the call chose, or null if that is nothing or an interceptor refused its result. */
    synchronized JournalEvent.ToolsSelected finished(String callId, ToolOutput output) {
        List<String> names = found.remove(callId);
        if (names == null || names.isEmpty() || output.error()) {
            return null;
        }
        chosen.addAll(names);
        return new JournalEvent.ToolsSelected(callId, names);
    }

    synchronized Set<String> names() {
        return Set.copyOf(chosen);
    }
}
