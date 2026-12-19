// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;

/**
 * Thrown by a tool whose nested run paused for a decision. The calling run pauses too, leaving
 * the call unfinished, and resumes the nested run when it resumes.
 */
final class NestedRunWaiting extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<PendingDecision> pending;

    NestedRunWaiting(List<PendingDecision> pending) {
        super("A nested run is waiting for a decision", null, false, false);
        this.pending = List.copyOf(pending);
    }

    List<PendingDecision> pending() {
        return pending;
    }
}
