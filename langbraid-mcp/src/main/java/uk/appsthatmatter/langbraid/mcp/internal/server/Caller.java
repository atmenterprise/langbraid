// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import uk.appsthatmatter.langbraid.server.access.Request;

/**
 * Who makes a request, with their tenant, as the application's authenticator says. {@link McpEndpoint} makes one for
 * each HTTP request, and nothing else says who a user is.
 */
record Caller(
        Request request, uk.appsthatmatter.langbraid.server.access.Caller identity) {}
