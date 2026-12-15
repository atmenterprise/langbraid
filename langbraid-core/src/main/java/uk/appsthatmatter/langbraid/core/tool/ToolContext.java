package uk.appsthatmatter.langbraid.core.tool;

import uk.appsthatmatter.langbraid.core.run.CallContext;

/** Describes the tool call in progress. */
public interface ToolContext extends CallContext {

    /** The same each time this call is repeated. Pass it to systems that can ignore repeats. */
    String idempotencyKey();
}
