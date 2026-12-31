// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.record;

import java.util.Optional;

/**
 * Decides what to leave out of an exported run record. The journal itself is not changed. Names and
 * IDs always stay, including the run's user and tenant and who made a decision.
 */
@FunctionalInterface
public interface Redaction {

    /** Leaves nothing out. */
    Redaction NONE = (field, toolName) -> Optional.empty();

    /** A kind of content that a run record can contain. */
    enum Field {
        INSTRUCTIONS, MESSAGE_TEXT, REASONING, TOOL_ARGUMENTS, TOOL_RESULT, OUTPUT, ERROR,
        /** Why a person rejected a tool call. */
        DECISION_REASON,
        /** A graph's state, which is passed to and returned by its steps. */
        STATE
    }

    /**
     * Returns why a value must be left out, or nothing to keep it. The reason is exported.
     *
     * @param toolName the tool the value belongs to, the graph node for {@code STATE}, or null
     */
    Optional<String> reasonToRedact(Field field, String toolName);
}
