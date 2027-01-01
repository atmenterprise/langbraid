// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import java.util.Map;

/**
 * A tool as hosts see it. None is read-only: each can start or go on with a run.
 *
 * @param openWorld whether a call can reach other systems, through the tools of an agent
 */
record ToolDefinition(String name, String description, Map<String, Object> inputSchema,
        Map<String, Object> outputSchema, boolean idempotent, boolean openWorld) {}
