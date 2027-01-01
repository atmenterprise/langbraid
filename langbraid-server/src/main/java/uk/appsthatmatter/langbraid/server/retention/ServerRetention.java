// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.retention;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.retention.RetentionDecision;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Deletes finished runs and conversations from the stores of a server's agents and graphs, as
 * {@code Retention} does, together with what the server keeps about them: their input, their events
 * and their idempotency keys. Content goes from the content stores of the agents that are served.
 *
 * <pre>{@code
 * server.retention().deleteFinishedBefore(Instant.now().minus(Duration.ofDays(30)));
 * }</pre>
 *
 * <p>It works on every run in those stores, including those that the application started itself. It
 * is for the application, and doesn't check who asks. Nothing is deleted unless it is called.
 *
 * <p><b>Idempotency keys.</b> The key that started a deleted run answers {@code run_deleted}, so
 * that a client that repeats its request doesn't start it again. Only a hash of the request is
 * kept for that. {@link #deleteFinishedBefore} forgets such a key some time after the deletion, as
 * keys would otherwise pile up for ever. The same request with the same key then starts a new run.
 * So keep keys for longer than any client goes on retrying: see {@link #withDeletedKeysKeptFor}.
 */
public interface ServerRetention {

    /** How long the keys of deleted runs are kept unless another time is set: 30 days. */
    Duration DEFAULT_KEY_TIME = Duration.ofDays(30);

    /** Only finds out what would be deleted. */
    ServerRetention dryRun();

    /**
     * Also deletes what runs saved in this store. Name the content stores of agents that the
     * server no longer serves, or that the application wrapped in a tool of its own: the server
     * doesn't know these, and nothing finds their content once the runs are gone.
     */
    ServerRetention withContent(ContentStore contents);

    /** Tells {@code listener} about each run or conversation that is deleted or kept. */
    ServerRetention withListener(Consumer<RetentionDecision> listener);

    /**
     * How long the idempotency key of a deleted run goes on answering {@code run_deleted}, from the
     * deletion on.
     */
    ServerRetention withDeletedKeysKeptFor(Duration time);

    /**
     * Deletes one finished run.
     *
     * <p>0.1.1 didn't store which key started a run. The key's entry, which holds the input, is
     * found if the run started within a minute of the key's first use and the store can list runs.
     * Otherwise {@link #deleteFinishedBefore} removes it later. Either way, the key never starts
     * the run again.
     *
     * @throws UnsupportedOperationException if a store can't delete runs. Nothing is deleted.
     */
    RetentionReport deleteRun(RunId run);

    /**
     * Deletes one conversation.
     *
     * @param id where it is stored. {@code Caller.conversation} gives this for a client's ID.
     * @throws UnsupportedOperationException if a store can't delete runs. Nothing is deleted.
     */
    RetentionReport deleteConversation(ConversationId id);

    /**
     * Deletes every run that finished before a time, and every conversation whose latest turn did.
     * It also forgets the keys of runs that were deleted long enough ago.
     *
     * @throws UnsupportedOperationException if a store can't list or delete runs. Nothing is
     *     deleted.
     */
    RetentionReport deleteFinishedBefore(Instant before);
}
