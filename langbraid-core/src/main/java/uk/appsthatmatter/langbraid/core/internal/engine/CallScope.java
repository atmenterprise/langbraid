// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;

/**
 * One model or tool call in a run.
 *
 * @param cancellation cancelled when the call must stop
 */
record CallScope(RunScope run, String callId, Cancellation cancellation) implements ToolContext {

    /** A call that stops only with its run. */
    CallScope(RunScope run, String callId) {
        this(run, callId, run.cancellation());
    }

    /** The same call, which can also be stopped by itself. */
    CallScope stoppedBy(Cancellation value) {
        return new CallScope(run, callId, value);
    }

    @Override
    public RunId runId() {
        return run.runId();
    }

    @Override
    public String agentName() {
        return run.agentName();
    }

    @Override
    public String user() {
        return run.user();
    }

    @Override
    public String tenant() {
        return run.tenant();
    }

    @Override
    public String idempotencyKey() {
        return callId;
    }
}
