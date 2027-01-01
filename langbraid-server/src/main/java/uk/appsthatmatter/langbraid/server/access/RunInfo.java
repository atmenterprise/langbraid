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
 * @param tenant the tenant of the user who started it, or null if they had none
 */
public record RunInfo(RunId id, String target, String owner, String tenant) {

    public RunInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(owner, "owner");
    }

    /** A run whose owner has no tenant. */
    public RunInfo(RunId id, String target, String owner) {
        this(id, target, owner, null);
    }
}
