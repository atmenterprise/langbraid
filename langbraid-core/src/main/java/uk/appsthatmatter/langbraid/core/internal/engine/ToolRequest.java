package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.tool.Tool;

/**
 * One tool call that the model asked for.
 *
 * @param tool the tool, or null if there is none with that name
 */
record ToolRequest(CallScope scope, String modelCallId, Part.ToolCall call, Tool tool) {}
