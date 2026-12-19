// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

import java.util.List;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * A run segment that is starting: a new run, or a run resumed after a pause or crash.
 *
 * @param parent the tool call that started this run, or null if the application started it
 * @param earlier the traces of this run's earlier segments, oldest first
 */
public record Segment(
        RunId runId, String agentName, ToolCallObservation parent, List<TraceRef> earlier) {

    public Segment {
        earlier = List.copyOf(earlier);
    }

    public boolean isResumed() {
        return !earlier.isEmpty();
    }
}
