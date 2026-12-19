// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.tool;

/**
 * The body of a typed tool. It may return a {@link ToolOutput}, a string that is sent as it is,
 * or anything else to be sent as JSON.
 */
@FunctionalInterface
public interface ToolFunction<I extends Record> {

    Object apply(I input, ToolContext context) throws Exception;
}
