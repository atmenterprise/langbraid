// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import uk.appsthatmatter.langbraid.core.run.Cancellation;

/** Runs blocking work on the current thread so that cancellation can interrupt it. */
final class Interruptible {

    @FunctionalInterface
    interface Work<T, E extends Exception> {
        T run() throws E;
    }

    private final Thread thread = Thread.currentThread();
    private boolean running = true;
    private boolean interrupted;

    private Interruptible() {}

    static <T, E extends Exception> T run(Cancellation cancellation, Work<T, E> work) throws E {
        Interruptible current = new Interruptible();
        Cancellation.Registration registration = cancellation.onCancel(current::interrupt);
        try {
            return work.run();
        } finally {
            registration.close();
            current.finish();
        }
    }

    private synchronized void interrupt() {
        if (running) {
            interrupted = true;
            thread.interrupt();
        }
    }

    /** Clears an interrupt sent by this class, so that it can't affect the caller's later work. */
    private synchronized void finish() {
        running = false;
        if (interrupted) {
            Thread.interrupted();
        }
    }
}
