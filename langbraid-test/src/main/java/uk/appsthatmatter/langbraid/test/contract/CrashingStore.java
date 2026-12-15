package uk.appsthatmatter.langbraid.test.contract;

import java.util.List;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Wraps a store and stops the "process" at one append, either just before or just after the
 * entry is saved. After that every append fails, as if the process had died, until a new
 * process takes over.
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
    private final When when;
    private int appends;
    private boolean dead;
    private boolean crashed;
    private RunId firstRun;
    private JournalEntry crashedEntry;

    CrashingStore(RunStore inner, int crashAt, When when) {
        this.inner = inner;
        this.crashAt = crashAt;
        this.when = when;
    }

    @Override
    public synchronized void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
        if (dead) {
            throw new Crash();
        }
        if (firstRun == null) {
            firstRun = run;
        }
        if (appends++ == crashAt) {
            dead = true;
            crashed = true;
            crashedEntry = entries.getFirst();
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

    /** A new process starts using the store. */
    synchronized void restart() {
        dead = false;
    }

    synchronized boolean crashed() {
        return crashed;
    }

    /** The first run written, or null if nothing was saved. */
    synchronized RunId firstRun() {
        return firstRun == null || inner.read(firstRun).isEmpty() ? null : firstRun;
    }

    /** Whether the crash happened after saving the start of a tool, but before it ran. */
    synchronized boolean crashedBeforeToolRan() {
        return crashed && when == When.AFTER_SAVING && crashedEntry.type().equals("tool_started");
    }
}
