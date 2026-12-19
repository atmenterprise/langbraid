// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import java.util.ArrayList;
import java.util.List;

/** Asks work in progress to stop. It can be cancelled once, from any thread. */
public final class Cancellation {

    /** Removes an action that is no longer needed. */
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }

    /** Gives each registered action its own identity, so the same one can be added twice. */
    private static final class Entry {
        private final Runnable action;

        private Entry(Runnable action) {
            this.action = action;
        }
    }

    private final List<Entry> entries = new ArrayList<>();
    private boolean cancelled;

    /** Runs every registered action, even if one of them throws. */
    public void cancel() {
        List<Entry> toRun;
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            toRun = List.copyOf(entries);
            entries.clear();
        }
        RuntimeException failure = null;
        for (Entry entry : toRun) {
            try {
                entry.action.run();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public synchronized boolean isCancelled() {
        return cancelled;
    }

    /** Runs the action on cancellation, or immediately if that has already happened. */
    public Registration onCancel(Runnable action) {
        Entry entry = new Entry(action);
        synchronized (this) {
            if (!cancelled) {
                entries.add(entry);
                return () -> remove(entry);
            }
        }
        action.run();
        return () -> { };
    }

    private synchronized void remove(Entry entry) {
        entries.remove(entry);
    }
}
