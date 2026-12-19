// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

/** Why the model stopped. Tool calls may only be run after {@link #TOOL_CALLS}. */
public enum StopReason {
    COMPLETE,
    TOOL_CALLS,
    /** The output was cut off, so any tool arguments may be incomplete. */
    MAX_TOKENS,
    REFUSED,
    OTHER
}
