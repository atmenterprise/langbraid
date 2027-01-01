// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.function.LongSupplier;
import uk.appsthatmatter.langbraid.core.tool.ToolPolicy;

/**
 * Refuses calls to a tool that keeps failing. It is closed while the tool works, opens after
 * enough failures in a row, and then lets one trial call through at a time until one succeeds.
 */
final class ToolBreaker {

    /** Lets one call run. The latest trial is known by its identity. */
    static final class Permit {

        private final int period;
        private final boolean trial;

        private Permit(int period, boolean trial) {
            this.period = period;
            this.trial = trial;
        }
    }

    private final int maxFailures;
    private final long openNanos;
    private final LongSupplier nanos;
    private int failures;
    private boolean open;
    /** When it opened, or when the latest trial started or failed. */
    private long waitingSince;
    private Permit trial;
    /** Whether a trial ended without a result, so that the next can start at once. */
    private boolean trialDue;
    /** Changes each time it opens or closes, so that calls from before don't count. */
    private int period;

    ToolBreaker(ToolPolicy.CircuitBreaker settings, LongSupplier nanos) {
        this.maxFailures = settings.failures();
        this.openNanos = Nanos.of(settings.openFor());
        this.nanos = nanos;
    }

    /**
     * Whether a call would be refused now. A trial that takes too long is given up, so that a
     * tool that never returns can't keep the breaker open.
     */
    synchronized boolean refuses() {
        return open && !trialDue && nanos.getAsLong() - waitingSince < openNanos;
    }

    /**
     * Lets a call run.
     *
     * @param mustRun whether to let it through even if others are refused
     * @return null if the call is refused
     */
    synchronized Permit start(boolean mustRun) {
        if (refuses()) {
            return mustRun ? new Permit(period, false) : null;
        }
        Permit permit = new Permit(period, open);
        if (open) {
            trial = permit;
            trialDue = false;
            waitingSince = nanos.getAsLong();
        }
        return permit;
    }

    synchronized void succeeded(Permit permit) {
        if (open && permit.trial && permit.period == period) {
            // Even if it took so long that another trial has started.
            open = false;
            changed();
        } else if (counts(permit)) {
            failures = 0;
        }
    }

    synchronized void failed(Permit permit) {
        if (permit == trial) {
            trial = null;
            waitingSince = nanos.getAsLong();
        } else if (counts(permit) && ++failures >= maxFailures) {
            open = true;
            waitingSince = nanos.getAsLong();
            changed();
        }
    }

    /** The call ended without showing whether the tool works, so another may be the trial. */
    synchronized void undecided(Permit permit) {
        if (permit == trial) {
            trial = null;
            trialDue = true;
        }
    }

    private boolean counts(Permit permit) {
        return !open && permit.period == period;
    }

    private void changed() {
        failures = 0;
        trial = null;
        trialDue = false;
        period++;
    }
}
