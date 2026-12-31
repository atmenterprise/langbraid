// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.concurrent.Semaphore;

/**
 * Limits how many parallel branches of one graph run are running at once. A branch that starts
 * branches of its own gives up its place while it waits for them. So every branch that has a
 * place can go on, and nested branches can't deadlock.
 */
final class BranchSlots {

    /** Null without a limit. */
    private final Semaphore slots;

    /** @param limit the most branches to run at once, or 0 for no limit */
    BranchSlots(int limit) {
        slots = limit == 0 ? null : new Semaphore(limit, true);
    }

    /** Waits for a place for a branch that is about to start. */
    void enter() throws InterruptedException {
        if (slots != null) {
            slots.acquire();
        }
    }

    /**
     * Waits for a place for a branch whose own branches have ended. It isn't interrupted, so that
     * the branch always has a place to give up when it ends. The run doesn't wait for this when
     * it is stopped: only the branch's abandoned thread does.
     */
    void enterAgain() {
        if (slots != null) {
            slots.acquireUninterruptibly();
        }
    }

    void leave() {
        if (slots != null) {
            slots.release();
        }
    }
}
