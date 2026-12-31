// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/**
 * One tool call that the model asked for, ready to run.
 *
 * @param call the call, with the arguments that a person may have replaced
 * @param tool the tool, or null if there is none with that name
 * @param startedBefore whether the tool already started in an earlier segment of the run
 */
record ToolRequest(
        CallScope scope, String modelCallId, Part.ToolCall call, Tool tool, ToolEffect effect,
        boolean startedBefore) {}
