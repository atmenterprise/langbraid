// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.run.Cancellation;

/**
 * Optional settings for one call to run or resume.
 *
 * @param onEvent receives events one at a time. It can be called from different threads, and a
 *     slow consumer slows the run. If it throws, the error is logged and the run continues.
 * @param cancellation stops the run when it is cancelled
 * @param allowChangedAgent lets a run resume although the agent's instructions, tools or output
 *     type have changed since it started. The rest of the run uses the new definition.
 */
public record RunOptions(
        Consumer<RunEvent> onEvent, Cancellation cancellation, boolean allowChangedAgent) {

    public RunOptions {
        Objects.requireNonNull(onEvent, "onEvent");
        Objects.requireNonNull(cancellation, "cancellation");
    }

    public static RunOptions defaults() {
        return new RunOptions(event -> { }, new Cancellation(), false);
    }

    public RunOptions withEvents(Consumer<RunEvent> value) {
        return new RunOptions(value, cancellation, allowChangedAgent);
    }

    public RunOptions withCancellation(Cancellation value) {
        return new RunOptions(onEvent, value, allowChangedAgent);
    }

    public RunOptions allowingChangedAgent() {
        return new RunOptions(onEvent, cancellation, true);
    }
}
