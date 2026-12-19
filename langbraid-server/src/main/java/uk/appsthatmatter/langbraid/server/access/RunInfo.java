// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

import java.util.Objects;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * A run that the server started.
 *
 * @param target the name of the agent or graph that runs
 * @param owner the user who started it
 */
public record RunInfo(RunId id, String target, String owner) {

    public RunInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(owner, "owner");
    }
}
