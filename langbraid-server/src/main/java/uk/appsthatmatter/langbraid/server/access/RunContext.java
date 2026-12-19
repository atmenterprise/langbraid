// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.access;

/**
 * Runs each run segment in a context taken from the request that started it. A segment runs on
 * its own thread, so a context the request set up, such as a trace, doesn't reach it otherwise.
 *
 * <p>For OpenTelemetry, with {@code langbraid-otel}, this puts a run in the trace of the client
 * that started it or decided on it:
 *
 * <pre>{@code
 * .runContext((request, segment) ->
 *         TraceContext.extract(openTelemetry, request.headers()).wrap(segment))
 * }</pre>
 */
@FunctionalInterface
public interface RunContext {

    /** Runs nothing around the segment. */
    RunContext NONE = (request, segment) -> segment;

    /**
     * Returns what to run instead of {@code segment}. It must run {@code segment} once, on the
     * thread it is called on.
     */
    Runnable wrap(Request request, Runnable segment);
}
