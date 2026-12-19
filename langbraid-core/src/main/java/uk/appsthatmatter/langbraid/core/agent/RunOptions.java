// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Optional settings for one call to run or resume.
 *
 * @param onEvent receives events one at a time. It can be called from different threads, and a
 *     slow consumer slows the run. If it throws, the error is logged and the run continues.
 * @param cancellation stops the run when it is cancelled
 * @param allowChangedAgent lets a run resume although the agent's instructions, tools or output
 *     type have changed since it started. The rest of the run uses the new definition.
 * @param runId the ID a new run gets, or null for a random one. Ignored when resuming.
 */
public record RunOptions(
        Consumer<RunEvent> onEvent,
        Cancellation cancellation,
        boolean allowChangedAgent,
        RunId runId) {

    public RunOptions {
        Objects.requireNonNull(onEvent, "onEvent");
        Objects.requireNonNull(cancellation, "cancellation");
    }

    public RunOptions(
            Consumer<RunEvent> onEvent, Cancellation cancellation, boolean allowChangedAgent) {
        this(onEvent, cancellation, allowChangedAgent, null);
    }

    public static RunOptions defaults() {
        return new RunOptions(event -> { }, new Cancellation(), false, null);
    }

    public RunOptions withEvents(Consumer<RunEvent> value) {
        return new RunOptions(value, cancellation, allowChangedAgent, runId);
    }

    public RunOptions withCancellation(Cancellation value) {
        return new RunOptions(onEvent, value, allowChangedAgent, runId);
    }

    public RunOptions allowingChangedAgent() {
        return new RunOptions(onEvent, cancellation, true, runId);
    }

    /**
     * Gives a new run this ID, so that the application knows it before the run starts, for
     * example to record who started it. The run fails with a {@code ConflictException} if the
     * store already has a run with this ID.
     */
    public RunOptions withRunId(RunId value) {
        return new RunOptions(onEvent, cancellation, allowChangedAgent,
                Objects.requireNonNull(value, "runId"));
    }
}
