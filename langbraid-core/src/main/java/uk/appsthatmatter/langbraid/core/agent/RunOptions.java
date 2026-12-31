// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.agent;

import java.util.Objects;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;

/**
 * Optional settings for one call to run or resume.
 *
 * @param onEvent receives events one at a time. It can be called from different threads, and a
 *     slow consumer slows the run. If it throws, the error is logged and the run continues.
 * @param cancellation stops the run when it is cancelled
 * @param allowChangedAgent lets a run resume although the agent's instructions, tools or output
 *     type have changed since it started. The rest of the run uses the new definition.
 * @param runId the ID a new run gets, or null for a random one. Ignored when resuming.
 * @param user who a new run works for, or null. Ignored when resuming: a run keeps the user it
 *     started with.
 * @param tenant the customer or organisation a new run works for, or null. Ignored when resuming,
 *     like {@code user}.
 * @param conversation the conversation that a new run is the next turn of, or null. Ignored when
 *     resuming, like {@code user}.
 */
public record RunOptions(
        Consumer<RunEvent> onEvent,
        Cancellation cancellation,
        boolean allowChangedAgent,
        RunId runId,
        String user,
        String tenant,
        ConversationId conversation) {

    public RunOptions {
        Objects.requireNonNull(onEvent, "onEvent");
        Objects.requireNonNull(cancellation, "cancellation");
        checkNotBlank(user, "user");
        checkNotBlank(tenant, "tenant");
    }

    public RunOptions(
            Consumer<RunEvent> onEvent, Cancellation cancellation, boolean allowChangedAgent,
            RunId runId, String user, String tenant) {
        this(onEvent, cancellation, allowChangedAgent, runId, user, tenant, null);
    }

    public RunOptions(
            Consumer<RunEvent> onEvent, Cancellation cancellation, boolean allowChangedAgent,
            RunId runId) {
        this(onEvent, cancellation, allowChangedAgent, runId, null, null);
    }

    public RunOptions(
            Consumer<RunEvent> onEvent, Cancellation cancellation, boolean allowChangedAgent) {
        this(onEvent, cancellation, allowChangedAgent, null);
    }

    public static RunOptions defaults() {
        return new RunOptions(event -> { }, new Cancellation(), false, null);
    }

    public RunOptions withEvents(Consumer<RunEvent> value) {
        return new RunOptions(
                value, cancellation, allowChangedAgent, runId, user, tenant, conversation);
    }

    public RunOptions withCancellation(Cancellation value) {
        return new RunOptions(
                onEvent, value, allowChangedAgent, runId, user, tenant, conversation);
    }

    public RunOptions allowingChangedAgent() {
        return new RunOptions(
                onEvent, cancellation, true, runId, user, tenant, conversation);
    }

    /**
     * Gives a new run this ID, so that the application knows it before the run starts, for
     * example to record who started it. The run fails with a {@code ConflictException} if the
     * store already has a run with this ID.
     */
    public RunOptions withRunId(RunId value) {
        return new RunOptions(onEvent, cancellation, allowChangedAgent,
                Objects.requireNonNull(value, "runId"), user, tenant, conversation);
    }

    /**
     * Says who a new run works for. Tools, interceptors and tool providers read it from
     * {@link RunContext#user()}, and so do the agents and graphs that the run calls. It is stored
     * with the run and exported in its record, where a {@code Redaction} can't leave it out, so
     * prefer an opaque ID to a name or address, and never pass a credential.
     *
     * <p>Someone else can resume the run, for example to approve a call. The run still works for
     * the user it started with, so this setting is ignored when resuming.
     *
     * @param value the user, or null for none
     */
    public RunOptions withUser(String value) {
        return new RunOptions(
                onEvent, cancellation, allowChangedAgent, runId, value, tenant, conversation);
    }

    /**
     * Says which customer or organisation a new run works for. It follows the same rules as
     * {@link #withUser}, and is read from {@link RunContext#tenant()}.
     *
     * @param value the tenant, or null for none
     */
    public RunOptions withTenant(String value) {
        return new RunOptions(onEvent, cancellation, allowChangedAgent, runId, user, value,
                conversation);
    }

    /**
     * Makes a new run the next turn of a conversation: the model is sent the earlier turns that
     * completed, and then the new input. Turns that failed, were cancelled or reached a limit
     * are left out. Each turn is a run of its own, with its own limits, usage and cost.
     *
     * <pre>{@code
     * ConversationId id = ConversationId.random();
     * agent.run("What is your refund policy?", RunOptions.defaults().withConversation(id));
     * agent.run("And for sale items?", RunOptions.defaults().withConversation(id));
     * }</pre>
     *
     * <p>Every turn must have the same user and tenant as the first, or the same lack of them.
     * Different agents can take turns if they use the same store. If the instructions, tools,
     * output type or model have changed since an earlier turn, its reasoning is not sent again.
     * An agent without tools is sent only the input and the answer of turns that had others.
     *
     * <p>Only agents take part in conversations, not graphs. The agents and graphs that a turn
     * calls have runs of their own, outside the conversation.
     *
     * <p>Starting a turn throws, and leaves the conversation as it was:
     *
     * <ul>
     *   <li>{@link ConversationBusyException} if the latest turn is running, is paused, or
     *       stopped because its process ended. It names the run to resume.
     *   <li>{@link ConflictException}, which includes the above, if another turn started at the
     *       same time.
     *   <li>{@link ConversationAccessException} if the user or tenant differs.
     *   <li>{@link MissingTurnException} if the store no longer has an earlier turn.
     * </ul>
     *
     * @param value the conversation, or null for none
     */
    public RunOptions withConversation(ConversationId value) {
        return new RunOptions(
                onEvent, cancellation, allowChangedAgent, runId, user, tenant, value);
    }

    private static void checkNotBlank(String value, String name) {
        if (value != null && value.isBlank()) {
            throw new IllegalArgumentException("The " + name + " must not be blank");
        }
    }
}
