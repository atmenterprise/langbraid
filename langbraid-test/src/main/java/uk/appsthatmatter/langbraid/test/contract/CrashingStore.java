// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.contract;

import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Wraps a store and stops the "process" at one append, either just before or just after its
 * entries are saved. An append of several entries is one crash point, as it saves all or none. The append is chosen by its position, or as the first one after something
 * happened. After that every append fails, as if the process had died, until a new
 * process takes over. Each process writes through its own {@link #process()} view, so threads
 * of a dead process that are still running can never write again, even after a restart.
 */
final class CrashingStore implements RunStore {

    /** Thrown where a real process would have ended. */
    static final class Crash extends Error {

        private static final long serialVersionUID = 1L;

        Crash() {
            super("Simulated crash", null, false, false);
        }
    }

    enum When { BEFORE_SAVING, AFTER_SAVING }

    private final RunStore inner;
    private final int crashAt;
    private final BooleanSupplier trigger;
    private final When when;
    private int appends;
    private int generation;
    private boolean dead;
    private boolean crashed;
    private RunId firstRun;
    private JournalEntry crashedEntry;

    CrashingStore(RunStore inner, int crashAt, When when) {
        this(inner, crashAt, null, when);
    }

    private CrashingStore(RunStore inner, int crashAt, BooleanSupplier trigger, When when) {
        this.inner = inner;
        this.crashAt = crashAt;
        this.trigger = trigger;
        this.when = when;
    }

    /** Crashes once, before saving the first append made after {@code trigger} is true. */
    static CrashingStore after(RunStore inner, BooleanSupplier trigger) {
        return new CrashingStore(inner, -1, trigger, When.BEFORE_SAVING);
    }

    /** The store as one process sees it: once that process has crashed, it cannot write. */
    synchronized RunStore process() {
        int owner = generation;
        return new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                CrashingStore.this.append(owner, run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return inner.read(run);
            }

            @Override
            public boolean exists(RunId run) {
                return inner.exists(run);
            }

            @Override
            public List<JournalEntry> readFromLast(RunId run, String type) {
                return inner.readFromLast(run, type);
            }

            @Override
            public void delete(RunId run) {
                CrashingStore.this.delete(owner, run);
            }

            @Override
            public List<JournalEnd> listByLastEntry(
                    String type, Instant before, JournalEnd after, int limit) {
                return inner.listByLastEntry(type, before, after, limit);
            }
        };
    }

    @Override
    public synchronized void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
        append(generation, run, expectedSequence, entries);
    }

    @Override
    public synchronized void delete(RunId run) {
        delete(generation, run);
    }

    /** Not a crash point, but a dead process can't delete either. */
    private synchronized void delete(int owner, RunId run) {
        if (dead || owner != generation) {
            throw new Crash();
        }
        inner.delete(run);
    }

    private synchronized void append(
            int owner, RunId run, long expectedSequence, List<JournalEntry> entries) {
        if (dead || owner != generation) {
            throw new Crash();
        }
        if (firstRun == null) {
            firstRun = run;
        }
        boolean crashNow = trigger == null
                ? appends == crashAt
                : !crashed && trigger.getAsBoolean();
        appends++;
        if (crashNow) {
            dead = true;
            crashed = true;
            crashedEntry = entries.getLast();
            if (when == When.AFTER_SAVING) {
                inner.append(run, expectedSequence, entries);
            }
            throw new Crash();
        }
        inner.append(run, expectedSequence, entries);
    }

    @Override
    public List<JournalEntry> read(RunId run) {
        return inner.read(run);
    }

    @Override
    public boolean exists(RunId run) {
        return inner.exists(run);
    }

    @Override
    public List<JournalEntry> readFromLast(RunId run, String type) {
        return inner.readFromLast(run, type);
    }

    @Override
    public List<JournalEnd> listByLastEntry(
            String type, Instant before, JournalEnd after, int limit) {
        return inner.listByLastEntry(type, before, after, limit);
    }

    /** A new process starts using the store. */
    synchronized void restart() {
        generation++;
        dead = false;
    }

    synchronized boolean crashed() {
        return crashed;
    }

    /** The first run written, or null if nothing was saved. */
    synchronized RunId firstRun() {
        return firstRun == null || !inner.exists(firstRun) ? null : firstRun;
    }

    /**
     * The last entry being appended when the process crashed, or null if it hasn't. It is the one
     * the process would have acted on next.
     */
    synchronized JournalEntry crashedEntry() {
        return crashedEntry;
    }

    /** Whether the crash happened after saving its entries. */
    synchronized boolean crashedAfterSaving() {
        return crashed && when == When.AFTER_SAVING;
    }

    /** Whether the crash happened after saving the start of a tool, but before it ran. */
    synchronized boolean crashedBeforeToolRan() {
        return crashed && when == When.AFTER_SAVING && crashedEntry.type().equals("tool_started");
    }
}
