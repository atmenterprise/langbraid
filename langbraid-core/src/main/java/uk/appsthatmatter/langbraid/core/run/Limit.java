// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

/** Something a run can have too much of. */
public enum Limit {
    /** Requests sent to a model, including retries. */
    MODEL_CALLS,
    /** Input and output tokens. */
    TOKENS,
    /** Elapsed time in milliseconds. */
    DURATION,
    /** Agents called by other agents. */
    DEPTH,
    /** Steps run by a graph, counting each visit to a step in a loop. */
    STEPS
}
