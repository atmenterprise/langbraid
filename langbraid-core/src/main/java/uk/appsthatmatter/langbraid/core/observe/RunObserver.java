// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

/**
 * Receives what happens in runs, for telemetry. Pass one to the agent builder.
 *
 * <p>Methods are called on the run's threads, so they must return quickly. An exception from an
 * observer is logged and never fails a run. Agents called as tools report to the observer of the
 * run that called them.
 */
@FunctionalInterface
public interface RunObserver {

    /** Observes nothing. */
    RunObserver NONE = segment -> RunObservation.NONE;

    RunObservation segmentStarted(Segment segment);
}
