// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.conversation;

import java.time.Instant;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * One turn of a conversation, whatever became of it. Its run record says how it went.
 *
 * @param at when the turn was added to the conversation, just before its run started
 * @param started whether the store has the turn's run. False if the process ended before the
 *     run's first entry was saved, or if the run is only just starting.
 */
public record ConversationTurn(RunId run, String agentName, Instant at, boolean started) {

    public ConversationTurn {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(at, "at");
    }
}
