// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** Describes one model or tool call within a run. */
public interface CallContext extends RunContext {

    /** Unique across runs, and the same in events and in the run record. */
    String callId();
}
