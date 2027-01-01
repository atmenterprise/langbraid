// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.retention;

import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * What {@link Retention} did with one run or conversation.
 *
 * @param run the run, or null if a whole conversation was deleted or asked for
 * @param conversation the conversation that was deleted, or that the run is a turn of, or null
 * @param runs how many runs were deleted, including those that others started
 * @param kept why nothing was deleted, or null if it was
 */
public record RetentionDecision(
        RunId run, ConversationId conversation, long runs, KeptReason kept) {}
