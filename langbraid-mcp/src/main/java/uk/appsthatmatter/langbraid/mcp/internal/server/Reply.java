// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import java.util.Map;

/**
 * What a tool answers.
 *
 * @param structured the same as JSON, or null if there is no run to describe
 */
record Reply(boolean isError, String text, Map<String, Object> structured) {

    static Reply error(String text) {
        return new Reply(true, text, null);
    }
}
