// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.interceptor;

import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.tool.ToolContext;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/**
 * Wraps every tool call. It can observe the call, change the arguments or output, or answer
 * without calling {@code next}. An exception is handled as if the tool had thrown it.
 */
@FunctionalInterface
public interface ToolInterceptor {

    ToolOutput intercept(Part.ToolCall call, ToolContext context, Next next) throws Exception;

    /** The next interceptor, or the tool itself. */
    @FunctionalInterface
    interface Next {
        ToolOutput proceed(Part.ToolCall call) throws Exception;
    }
}
