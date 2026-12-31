// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/** Thrown when a tool runs longer than its policy allows. Interceptors can catch it. */
final class ToolTimedOut extends TimeoutException {

    private static final long serialVersionUID = 1L;

    ToolTimedOut(String toolName, Duration timeout) {
        super(toolName + " did not finish within " + timeout.toMillis() + " ms");
    }
}
