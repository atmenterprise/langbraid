// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.List;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.Tool;

/**
 * A tool that starts a run of its own, which can pause for a decision. When the calling run
 * resumes, the tool resumes that run instead of starting again.
 */
interface NestedRunTool extends Tool {

    /**
     * Checks decisions for the tool's run without changing it.
     *
     * @throws IllegalArgumentException if a decision doesn't match a pending call
     */
    void checkDecisions(RunStore store, RunId run, List<Decision> decisions);
}
