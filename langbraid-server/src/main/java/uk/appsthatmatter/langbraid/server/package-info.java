// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

/**
 * An HTTP server for an application's agents and graphs, described in
 * {@code spec/server.openapi.json}. Start with {@link uk.appsthatmatter.langbraid.server.LangbraidServer}.
 *
 * <ul>
 *   <li>{@code access}: who makes each request, what they may do, and the context their runs
 *       run in.
 * </ul>
 *
 * <p>Everything under {@code internal} is implementation detail and can change at any time.
 */
package uk.appsthatmatter.langbraid.server;
