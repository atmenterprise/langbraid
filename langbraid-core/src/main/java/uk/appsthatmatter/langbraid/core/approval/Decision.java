// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.approval;

import java.util.Objects;

/**
 * What a person decided about one tool call. Create one from a {@link PendingDecision}.
 *
 * <p>LangBraid records who decided, but doesn't check who they are. The application must
 * authenticate them before passing the decision on.
 *
 * @param reason why the call was rejected, or null
 * @param argumentsJson the replacement arguments, or null
 */
public record Decision(
        String callId, Outcome outcome, String decidedBy, String reason, String argumentsJson) {

    /** What happens to the tool call. */
    public enum Outcome { APPROVED, REJECTED, ARGUMENTS_REPLACED }

    public Decision {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(outcome, "outcome");
        if (decidedBy == null || decidedBy.isBlank()) {
            throw new IllegalArgumentException("A decision must say who made it");
        }
    }
}
