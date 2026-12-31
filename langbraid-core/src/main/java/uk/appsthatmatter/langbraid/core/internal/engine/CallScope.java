// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;

/** One model or tool call in a run. */
record CallScope(RunScope run, String callId) implements ToolContext {

    @Override
    public RunId runId() {
        return run.runId();
    }

    @Override
    public String agentName() {
        return run.agentName();
    }

    @Override
    public Cancellation cancellation() {
        return run.cancellation();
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
