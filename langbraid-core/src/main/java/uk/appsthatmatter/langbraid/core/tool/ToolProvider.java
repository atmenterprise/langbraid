// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

import java.util.List;
import uk.appsthatmatter.langbraid.core.run.RunContext;

/** Supplies tools that are not known until a run starts. They stay fixed for that run. */
@FunctionalInterface
public interface ToolProvider {

    List<Tool> tools(RunContext context);
}
