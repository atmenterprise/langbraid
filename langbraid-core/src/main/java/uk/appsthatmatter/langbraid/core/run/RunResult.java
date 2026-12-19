// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import java.util.List;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;

/** How a run, or one segment of it, ended. Failures are thrown as {@link AgentException}. */
public sealed interface RunResult<T> {

    RunId run();

    Usage usage();

    record Completed<T>(RunId run, T output, Usage usage) implements RunResult<T> {}

    /**
     * The run is paused until each pending call is decided. Pass the decisions to
     * {@code Agent.resume}, from this process or another that uses the same store.
     */
    record AwaitingDecision<T>(RunId run, List<PendingDecision> pending, Usage usage)
            implements RunResult<T> {

        public AwaitingDecision {
            pending = List.copyOf(pending);
        }
    }

    record LimitReached<T>(RunId run, Limit limit, Usage usage) implements RunResult<T> {}

    record Cancelled<T>(RunId run, Usage usage) implements RunResult<T> {}
}
