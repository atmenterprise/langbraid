// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.retention.KeptReason;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.retention.RetentionDecision;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.server.retention.ServerRetention;

/** Applies the core's retention to every store of the server, and then cleans the server's log. */
record RunsRetention(Runs runs, List<ContentStore> contents, boolean isDryRun,
        Consumer<RetentionDecision> listener, Duration keyTime) implements ServerRetention {

    @Override
    public ServerRetention dryRun() {
        return new RunsRetention(runs, contents, true, listener, keyTime);
    }

    @Override
    public ServerRetention withContent(ContentStore value) {
        List<ContentStore> all = new ArrayList<>(contents);
        all.add(Objects.requireNonNull(value, "contents"));
        return new RunsRetention(runs, List.copyOf(all), isDryRun, listener, keyTime);
    }

    @Override
    public ServerRetention withListener(Consumer<RetentionDecision> value) {
        return new RunsRetention(
                runs, contents, isDryRun, Objects.requireNonNull(value, "listener"), keyTime);
    }

    @Override
    public ServerRetention withDeletedKeysKeptFor(Duration time) {
        if (time.isNegative()) {
            throw new IllegalArgumentException("The time can't be negative");
        }
        return new RunsRetention(runs, contents, isDryRun, listener, time);
    }

    @Override
    public RetentionReport deleteRun(RunId run) {
        Objects.requireNonNull(run, "run");
        runs.checkCanDelete();
        for (RunStore store : runs.stores()) {
            if (store.exists(run)) {
                return retention(store, true).deleteRun(run);
            }
        }
        if (!runs.hasLostJournal(run)) {
            return kept(run, null);
        }
        // The application deleted it without telling the server, which still has its input.
        if (!isDryRun) {
            runs.forget(run, true);
            contents.forEach(content -> content.delete(run));
        }
        listener.accept(new RetentionDecision(run, null, 1, null));
        return new RetentionReport(1, 0, RetentionReport.NONE.kept());
    }

    @Override
    public RetentionReport deleteConversation(ConversationId id) {
        Objects.requireNonNull(id, "id");
        runs.checkCanDelete();
        RetentionReport report = null;
        for (RunStore store : runs.stores()) {
            if (new Conversations(store).read(id).isPresent()) {
                RetentionReport one = retention(store, false).deleteConversation(id);
                report = report == null ? one : report.plus(one);
            }
        }
        return report == null ? kept(null, id) : report;
    }

    @Override
    public RetentionReport deleteFinishedBefore(Instant before) {
        Objects.requireNonNull(before, "before");
        runs.checkCanDelete();
        runs.checkCanList();
        RetentionReport report = RetentionReport.NONE;
        for (RunStore store : runs.stores()) {
            report = report.plus(retention(store, false).deleteFinishedBefore(before));
        }
        if (!isDryRun) {
            runs.cleanKeys(before, Instant.now().minus(keyTime));
        }
        return report;
    }

    private RetentionReport kept(RunId run, ConversationId conversation) {
        listener.accept(new RetentionDecision(run, conversation, 0, KeptReason.UNKNOWN));
        return new RetentionReport(0, 0, Map.of(KeptReason.UNKNOWN, 1L));
    }

    private Retention retention(RunStore store, boolean findKeys) {
        Retention retention = new Retention(store)
                .withBeforeRun(run -> runs.forget(run, findKeys))
                .withListener(listener);
        for (ContentStore content : contents) {
            retention = retention.withContent(content);
        }
        return isDryRun ? retention.dryRun() : retention;
    }
}
