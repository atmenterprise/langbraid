// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

/**
 * Something an agent can do. Use {@link Tools#of} for the common case of a function that takes a
 * record.
 */
public interface Tool {

    ToolSpec spec();

    /**
     * Runs the tool. An exception is reported to the model as an error, except for
     * {@link FatalToolException}, which fails the run, and of a side effect's
     * {@link OutcomeUnknownException}, which pauses it.
     *
     * <p>The thread is interrupted if the run is stopped.
     *
     * @param argumentsJson arguments that match the tool's input schema
     */
    ToolOutput call(String argumentsJson, ToolContext context) throws Exception;
}
