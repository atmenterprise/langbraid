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
    STEPS,
    /**
     * The cost of model calls, in millionths of the currency of the prices. What was used
     * includes what was reserved for calls in progress and the call that would have started.
     */
    COST,
    /**
     * Input tokens of one model call. The next call would have needed more than the agent's
     * {@link uk.appsthatmatter.langbraid.core.context.ContextPolicy} allows,
     * and the conversation could not be made shorter.
     */
    CONTEXT
}
