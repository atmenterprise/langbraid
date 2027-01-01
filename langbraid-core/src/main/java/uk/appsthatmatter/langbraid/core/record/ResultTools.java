// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/**
 * Knows whose content a tool result shows. What {@code read_result} returned is part of another
 * tool's result, so it must be redacted if that tool's results are.
 */
final class ResultTools {

    /** The tools that each call to {@code read_result} read from, by the model's ID for it. */
    private final Map<String, Set<String>> readFrom = new HashMap<>();
    private final Set<String> all = new TreeSet<>();
    /** The tools whose content each summary can repeat, by the text that the model is sent. */
    private final Map<String, Set<String>> summaries = new HashMap<>();

    void offered(List<ToolSpec> tools) {
        tools.forEach(tool -> all.add(tool.name()));
    }

    void offered(String tool) {
        all.add(tool);
    }

    /** Adds the tools whose results a message has, which can be those of an earlier turn. */
    void offeredIn(Message message) {
        for (Part part : message.parts()) {
            if (part instanceof Part.ToolResult result) {
                all.add(result.toolName());
            }
        }
    }

    void summary(String sent, List<String> tools) {
        summaries.put(sent, Set.copyOf(tools));
    }

    /** The tools whose content a text can repeat because it is a summary, otherwise null. */
    Set<String> summarisedIn(String text) {
        return summaries.get(text);
    }

    /** @param tool the tool whose result was read, or null if that isn't known */
    void read(String toolCallId, String tool) {
        readFrom.computeIfAbsent(toolCallId, id -> new HashSet<>())
                .addAll(tool == null ? all : Set.of(tool));
    }

    /** The tools whose content a result in the run's own messages may show. */
    Set<String> of(Part.ToolResult result) {
        return of(result.toolName(), readFrom.getOrDefault(result.callId(), all));
    }

    /**
     * The tools whose content the ID in a call's arguments belongs to. The ID is part of a hash
     * of the content, which could confirm a guess.
     */
    Set<String> of(Part.ToolCall call) {
        return of(call.name(), readFrom.getOrDefault(call.id(), all));
    }

    /** The same for one call to {@code read_result}. */
    Set<String> of(String tool, String toolReadFrom) {
        return of(tool, toolReadFrom == null ? all : Set.of(toolReadFrom));
    }

    /**
     * The same for a request that an interceptor changed. It can include results of earlier
     * turns, whose tools this run doesn't know, so they could be any that the request mentions.
     */
    ResultTools in(ChatRequest request) {
        ResultTools unknown = new ResultTools();
        unknown.all.addAll(all);
        unknown.summaries.putAll(summaries);
        unknown.offered(request.tools());
        request.toolAdditions().forEach(addition -> unknown.offered(addition.tools()));
        request.messages().forEach(unknown::offeredIn);
        return unknown;
    }

    private static Set<String> of(String tool, Set<String> others) {
        if (!tool.equals(ContextPolicy.READ_RESULT)) {
            return Set.of(tool);
        }
        Set<String> tools = new TreeSet<>(others);
        tools.add(tool);
        return tools;
    }
}
