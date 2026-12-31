// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalCodec;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.Usage;

/** Ends the runs that a given-up run started, because nothing else can resume them. */
final class NestedRuns {

    private NestedRuns() {}

    /** Records every unfinished run below this one as cancelled, the deepest first. */
    static void cancel(RunStore store, RunId parent) {
        for (JournalEntry entry : store.read(parent)) {
            if (JournalCodec.decode(entry) instanceof JournalEvent.AgentCalled called) {
                RunId child = new RunId(called.childRunId());
                List<JournalEntry> journal = store.read(child);
                if (!journal.isEmpty() && !journal.getLast().endsRun()) {
                    cancel(store, child);
                    end(store, child, journal);
                }
            }
        }
    }

    private static void end(RunStore store, RunId run, List<JournalEntry> journal) {
        Usage usage;
        long cost;
        if (JournalCodec.decode(journal.getFirst()) instanceof JournalEvent.GraphStarted) {
            GraphHistory history = GraphHistory.of(store, run, journal);
            usage = history.usage();
            cost = history.cost();
        } else {
            RunHistory history = RunHistory.of(store, run, journal);
            usage = history.usage();
            cost = history.cost();
        }
        store.append(run, journal.size(), List.of(JournalCodec.encode(
                journal.size(), Instant.now(), new JournalEvent.RunFinished(
                        RunStatus.CANCELLED, null, null, null, usage, cost(journal, cost)))));
    }

    /** The run's cost in the currency that its journal used, or null if it has no prices. */
    private static JournalEvent.RunCost cost(List<JournalEntry> journal, long micros) {
        String currency = null;
        for (JournalEntry entry : journal) {
            switch (JournalCodec.decode(entry)) {
                case JournalEvent.ModelCallFinished e when e.cost() != null ->
                        currency = e.cost().currency();
                case JournalEvent.RunPaused e when e.cost() != null ->
                        currency = e.cost().currency();
                default -> { }
            }
        }
        if (currency == null && micros == 0) {
            return null;
        }
        BigDecimal amount = BigDecimal.valueOf(micros, 6).stripTrailingZeros();
        return new JournalEvent.RunCost(
                currency, amount.scale() < 0 ? amount.setScale(0) : amount);
    }
}
