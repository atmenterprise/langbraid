// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.run.Limit;

/**
 * Why a run must stop early.
 *
 * @param limit the limit reached, or null if the run was cancelled
 */
record Stop(Limit limit, long allowed, long used) {

    static final Stop CANCELLED = new Stop(null, 0, 0);

    boolean isCancellation() {
        return limit == null;
    }
}
