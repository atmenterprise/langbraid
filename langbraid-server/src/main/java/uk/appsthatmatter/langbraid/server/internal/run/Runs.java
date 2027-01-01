// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.conversation.Conversation;
import uk.appsthatmatter.langbraid.core.conversation.ConversationAccessException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationBusyException;
import uk.appsthatmatter.langbraid.core.conversation.ConversationTurn;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.conversation.MissingTurnException;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.ConversationId;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.server.access.Request;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunContext;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.server.internal.ApiException;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;

/**
 * Starts, describes and continues the server's runs, and checks who may.
 *
 * <p>Only one segment of a run runs at a time in this process. Everything that starts a segment,
 * or asks a paused run what it waits for, holds the run's lock.
 */
public final class Runs {

    private static final Logger LOG = LoggerFactory.getLogger(Runs.class);
    private static final long START_WAIT_SECONDS = 30;
    private static final int CACHED_RUNS = 10_000;
    private static final int LOCKS = 256;

    private static final String DELETED = "deleted";

    /** A run's status, and the record it came from, if the run has one yet. */
    private record State(String status, RunRecord record) {}

    private final Map<String, Target> targets;
    private final RunAccess access;
    private final RunContext context;
    private final ServerLog log;
    private final Map<String, LiveRun> live = new ConcurrentHashMap<>();
    /** Recently used runs, so that reading one doesn't read its journal each time. */
    private final Map<String, ServerLog.Accepted> accepted = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(256, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ServerLog.Accepted> eldest) {
                    return size() > CACHED_RUNS;
                }
            });
    /** A fixed set of locks, shared by runs whose IDs hash alike, so memory doesn't grow. */
    private final Object[] locks = new Object[LOCKS];
    private final int maxRunning;

    public Runs(Map<String, Target> targets, RunAccess access, RunContext context, ServerLog log,
            int maxRunning) {
        for (int i = 0; i < LOCKS; i++) {
            locks[i] = new Object();
        }
        this.maxRunning = maxRunning;
        this.targets = Map.copyOf(targets);
        this.access = access;
        this.context = context;
        this.log = log;
    }

    public ArrayNode targets(Caller caller) {
        ArrayNode list = ServerJson.array();
        targets.values().stream()
                .filter(target -> access.canStart(caller, target.name()))
                .sorted((a, b) -> a.name().compareTo(b.name()))
                .forEach(target -> list.addObject()
                        .put("name", target.name())
                        .put("kind", target.kind()));
        return list;
    }

    /** What {@link #start} did. {@code created} is false when the key had started a run. */
    public record Started(boolean created, ObjectNode run) {}

    /**
     * Starts a run, or returns the run that the user's idempotency key already started.
     *
     * @param key the idempotency key, or null if the client sent none
     */
    public Started start(Request request, Caller caller, String key, JsonNode body) {
        String name = body.path("target").asText(null);
        Target target = name == null ? null : targets.get(name);
        if (target == null || !access.canStart(caller, name)) {
            throw ApiException.badRequest("No agent or graph called " + name);
        }
        String input = target.input(body.get("input"));
        String conversation = conversationIn(body, caller, target);
        ServerLog.Accepted run = new ServerLog.Accepted(
                new RunInfo(RunId.random(), name, caller.user(), caller.tenant()), input,
                ServerLog.hash(name + "\n" + input
                        + (conversation == null ? "" : "\n" + conversation)),
                conversation, key == null ? null : ServerLog.keyLog(caller, key));
        ServerLog.Claim first = key == null || conversation == null
                ? null : log.claimed(run.keyLog());
        if (first == null && conversation != null) {
            // Refused before anything is written, unless another turn starts at the same time.
            new Conversations(target.conversations()).read(caller.conversation(conversation))
                    .ifPresent(found -> checkIdle(conversation, found, target));
        }
        if (key != null) {
            if (first == null) {
                first = log.claim(run);
            }
            if (!first.run().requestHash().equals(run.requestHash())) {
                throw new ApiException(422, "idempotency_key_reused",
                        "The idempotency key was used for a different request");
            }
            if (first.run() != run) {
                return startAgain(request, first.run().withInput(input));
            }
        }
        log.accept(run);
        LiveRun started;
        synchronized (lock(run.info().id().value())) {
            started = launch(request, run,
                    options -> target.start(input, options.withRunId(run.info().id())));
        }
        await(started, run);
        return new Started(true, describe(run));
    }

    /**
     * Answers a retry with the run that its key started. Starts the run only if the server stopped
     * before it could, never if it was deleted since.
     */
    private Started startAgain(Request request, ServerLog.Accepted run) {
        String id = run.info().id().value();
        LiveRun restarted = null;
        synchronized (lock(id)) {
            // Read again, because deleting the run takes the lock too.
            if (log.claimed(run.keyLog()).deleted()) {
                throw deleted();
            }
            log.accept(run);
            Target target = targetOf(run);
            State state = state(run, target);
            if (state.status().equals(DELETED)) {
                throw deleted();
            }
            if (state.status().equals("interrupted") && state.record() == null) {
                restarted = launch(request, run, options -> target.start(
                        run.inputJson(), options.withRunId(run.info().id())));
            }
        }
        if (restarted != null) {
            await(restarted, run);
        }
        return new Started(false, describe(run));
    }

    private static ApiException deleted() {
        return new ApiException(410, "run_deleted",
                "The run that the idempotency key started was deleted");
    }

    /** The ID of the conversation that the run is to join, or null. */
    private static String conversationIn(JsonNode body, Caller caller, Target target) {
        JsonNode id = body.path("conversation");
        if (id.isMissingNode() || id.isNull()) {
            return null;
        }
        if (!id.isTextual()) {
            throw ApiException.badRequest("conversation is a string");
        }
        if (target.conversations() == null) {
            throw ApiException.badRequest("Graph " + target.name()
                    + " can't take part in a conversation; only agents can");
        }
        try {
            caller.conversation(id.asText());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        return id.asText();
    }

    /** A caller's conversation with the agents that use one store. */
    private record Found(RunStore store, Target target, Conversation conversation) {}

    /**
     * Finds a conversation in the store of each agent. Agents that don't share a store don't share
     * conversations either, so one ID can have several.
     *
     * @throws ApiException 404 if the caller has no such conversation, whether or not others do
     */
    private List<Found> conversations(Caller caller, String id) {
        ConversationId stored;
        try {
            stored = caller.conversation(id);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound();
        }
        Map<RunStore, Target> stores = new IdentityHashMap<>();
        targets.values().stream().filter(target -> target.conversations() != null)
                .forEach(target -> stores.putIfAbsent(target.conversations(), target));
        List<Found> found = new ArrayList<>();
        stores.forEach((store, target) -> new Conversations(store).read(stored)
                .filter(read -> read.belongsTo(caller.user(), caller.tenant()))
                .ifPresent(read -> found.add(new Found(store, target, read))));
        if (found.isEmpty()) {
            throw ApiException.notFound();
        }
        return found;
    }

    /** The caller's conversation: each of its turns as a run, with its input, oldest first. */
    public ObjectNode conversation(Caller caller, String id) {
        record Turn(Target target, ConversationTurn turn) {}

        List<Turn> turns = new ArrayList<>();
        for (Found found : conversations(caller, id)) {
            found.conversation().turns()
                    .forEach(turn -> turns.add(new Turn(found.target(), turn)));
        }
        turns.sort(Comparator.comparing(turn -> turn.turn().at()));
        ObjectNode json = ServerJson.object().put("id", id);
        ArrayNode list = json.putArray("turns");
        for (Turn turn : turns) {
            ServerLog.Accepted run = runOf(caller, id, turn.turn());
            if (!access.canRead(caller, run.info())) {
                continue;
            }
            Target target = targets.getOrDefault(run.info().target(), turn.target());
            State state = state(run, target);
            ObjectNode item = describe(run, state);
            item.put("at", turn.turn().at().toString());
            RunRecord record = state.record() != null
                    ? state.record() : target.record(run.info().id());
            if (record != null) {
                item.set("input", ServerJson.read(record.toJson())
                        .at("/conversation/messages/0/parts/0/text"));
            }
            list.add(item);
        }
        return json;
    }

    /**
     * Deletes the caller's conversation: its runs, those that they started, what the server keeps
     * about them, and last the conversation itself. If that fails halfway, it can be repeated.
     */
    public void deleteConversation(Caller caller, String id) {
        List<Found> conversations = conversations(caller, id);
        // Check everything first, so that nothing is deleted if something can't be.
        for (Found found : conversations) {
            for (ConversationTurn turn : found.conversation().turns()) {
                if (!access.canDelete(caller, runOf(caller, id, turn).info())) {
                    throw ApiException.forbidden();
                }
            }
            checkIdle(id, found.conversation(), found.target());
        }
        try {
            log.checkCanDelete();
            conversations.forEach(found -> found.store().delete(RunId.random()));
        } catch (UnsupportedOperationException e) {
            throw new ApiException(501, "deletion_unsupported",
                    "The application's run store can't delete conversations");
        }
        for (Found found : conversations) {
            try {
                new Conversations(found.store()).delete(
                        found.conversation().id(), this::forget);
            } catch (ConversationBusyException e) {
                throw busy(id, e.run(), e.isPaused());
            }
        }
    }

    /**
     * Deletes what the server keeps about a run that is about to be deleted. Otherwise the run
     * would look as if it had never started, and a resume or a retry would repeat its effects.
     */
    private void forget(RunId run) {
        synchronized (lock(run.value())) {
            log.delete(run.value());
            accepted.remove(run.value());
        }
    }

    /** @throws ApiException 409 if the conversation's latest turn hasn't finished */
    private void checkIdle(String id, Conversation conversation, Target target) {
        ConversationTurn last = conversation.turns().getLast();
        State state = state(runOf(new Caller(conversation.user(), conversation.tenant()), id, last),
                target);
        switch (state.status()) {
            case "running" -> throw busy(id, last.run(), false);
            case "awaiting_decision" -> throw busy(id, last.run(), true);
            case "interrupted" -> {
                // Without a record, it never started, so it holds nothing up.
                if (state.record() != null) {
                    throw busy(id, last.run(), false);
                }
            }
            default -> { }
        }
    }

    private ApiException busy(String conversation, RunId run, boolean paused) {
        LiveRun running = live.get(run.value());
        String status = paused ? "awaiting_decision"
                : running != null && running.isRunning() ? "running" : "interrupted";
        String what = switch (status) {
            case "awaiting_decision" -> " is waiting for a decision. Decide on it first.";
            case "running" -> " is still running. Wait for it, or cancel it.";
            default -> " was interrupted. Resume it first, or cancel it.";
        };
        return new ApiException(409, "conversation_busy",
                "The latest turn of conversation " + conversation + " hasn't finished: run " + run
                        + what,
                ServerJson.object()
                        .put("runId", run.value())
                        .put("status", status)
                        .put("paused", paused));
    }

    /** A turn's run as the server accepted it, or as the turn says if the application started it. */
    private ServerLog.Accepted runOf(Caller owner, String conversation, ConversationTurn turn) {
        ServerLog.Accepted run = log.accepted(turn.run().value());
        return run != null ? run : new ServerLog.Accepted(
                new RunInfo(turn.run(), turn.agentName(), owner.user(), owner.tenant()),
                null, null, conversation, null);
    }

    /**
     * Returns the run if the user may see it.
     *
     * @throws ApiException 404 if there is no such run or the user may not see it
     */
    public ServerLog.Accepted visible(Caller caller, String id) {
        ServerLog.Accepted run = accepted.get(id);
        if (run == null) {
            // With the lock, so that a run that is being deleted isn't remembered.
            synchronized (lock(id)) {
                run = log.accepted(id);
                if (run == null || !targets.containsKey(run.info().target())) {
                    throw ApiException.notFound();
                }
                accepted.put(id, run);
            }
        }
        if (!access.canRead(caller, run.info())) {
            throw ApiException.notFound();
        }
        return run;
    }

    /** The run's status, with what it waits for, its output or why it stopped. */
    public ObjectNode describe(ServerLog.Accepted run) {
        return describe(run, state(run, targetOf(run)));
    }

    private ObjectNode describe(ServerLog.Accepted run, State state) {
        String id = run.info().id().value();
        ObjectNode json = ServerJson.object()
                .put("id", id)
                .put("target", run.info().target());
        if (run.conversation() != null) {
            json.put("conversation", run.conversation());
        }
        json.put("status", state.status());
        // An agent that is no longer served can't say what it waits for.
        if (state.status().equals("awaiting_decision")
                && targets.containsKey(run.info().target())) {
            json.set("pending", pendingJson(run));
        }
        if (state.record() != null) {
            JsonNode record = ServerJson.read(state.record().toJson()).path("run");
            for (String field : List.of("output", "error", "limit", "usage", "cost")) {
                if (record.has(field)) {
                    json.set(field, record.get(field));
                }
            }
        }
        return json;
    }

    /** The calls the run waits for. Empty unless it is awaiting a decision. */
    public ArrayNode pendingJson(ServerLog.Accepted run) {
        ArrayNode list = ServerJson.array();
        for (PendingDecision pending : pending(run).values()) {
            ObjectNode item = list.addObject()
                    .put("callId", pending.callId())
                    .put("tool", pending.toolName())
                    .put("reason", pending.reason().name().toLowerCase(Locale.ROOT));
            item.set("arguments", ServerJson.read(pending.argumentsJson()));
            if (pending.askedBy() != null) {
                item.put("askedBy", pending.askedBy());
            }
        }
        return list;
    }

    /**
     * Resumes a paused run with the user's decisions. The user is recorded as having made them,
     * whatever the body says.
     */
    public ObjectNode decide(Request request, Caller caller, String id, JsonNode body) {
        ServerLog.Accepted run = visible(caller, id);
        if (!access.canDecide(caller, run.info())) {
            throw ApiException.forbidden();
        }
        JsonNode requests = body.path("decisions");
        if (!requests.isArray() || requests.isEmpty()) {
            throw ApiException.badRequest("Send at least one decision");
        }
        Target target = targetOf(run);
        LiveRun started;
        synchronized (lock(id)) {
            Map<String, PendingDecision> pending = pending(run);
            if (pending.isEmpty()) {
                throw ApiException.conflict("Run " + id + " is not awaiting a decision");
            }
            List<Decision> decisions = new ArrayList<>();
            Set<String> decided = new HashSet<>();
            for (JsonNode asked : requests) {
                String callId = asked.path("callId").asText();
                PendingDecision call = pending.get(callId);
                if (call == null || !decided.add(callId)) {
                    throw ApiException.conflict(
                            "Run " + id + " is not awaiting one decision about " + callId);
                }
                decisions.add(decision(caller.user(), call, asked));
            }
            started = launch(request, run,
                    options -> target.resume(run.info().id(), decisions, options));
        }
        await(started, run);
        return describe(run);
    }

    /** Continues a run that was running when the server stopped. */
    public ObjectNode resume(Request request, Caller caller, String id) {
        ServerLog.Accepted run = visible(caller, id);
        if (!access.canResume(caller, run.info())) {
            throw ApiException.forbidden();
        }
        Target target = targetOf(run);
        LiveRun started;
        synchronized (lock(id)) {
            if (log.accepted(id) == null) {
                // Deleted meanwhile.
                throw ApiException.notFound();
            }
            State state = state(run, target);
            if (!state.status().equals("interrupted")) {
                throw ApiException.conflict("Run " + id + " is " + state.status()
                        + "; only an interrupted run can be resumed");
            }
            started = state.record() == null
                    ? launch(request, run, options -> target.start(run.inputJson(),
                            options.withRunId(run.info().id())))
                    : launch(request, run,
                            options -> target.resume(run.info().id(), List.of(), options));
        }
        await(started, run);
        return describe(run);
    }

    /**
     * Asks a running run to stop. It ends as cancelled at its next safe point. A turn that is
     * paused or interrupted also ends as cancelled, so that its conversation can go on without it.
     */
    public ObjectNode cancel(Request request, Caller caller, String id) {
        ServerLog.Accepted run = visible(caller, id);
        if (!access.canCancel(caller, run.info())) {
            throw ApiException.forbidden();
        }
        LiveRun givingUp = null;
        synchronized (lock(id)) {
            LiveRun running = live.get(id);
            if (running != null && running.isRunning()) {
                running.cancellation().cancel();
            } else if (run.conversation() != null && isHeldUp(run)) {
                Target target = targetOf(run);
                givingUp = launch(request, run, options -> {
                    options.cancellation().cancel();
                    return target.resume(run.info().id(), List.of(), options);
                });
            } else {
                throw ApiException.conflict("Run " + id + " is not running");
            }
        }
        if (givingUp != null) {
            await(givingUp, run);
        }
        return describe(run);
    }

    /** Whether the run has started and waits for someone to continue it. */
    private boolean isHeldUp(ServerLog.Accepted run) {
        State state = state(run, targetOf(run));
        return state.record() != null && (state.status().equals("awaiting_decision")
                || state.status().equals("interrupted"));
    }

    /** The run's record. A run that hasn't written anything yet has none. */
    public RunRecord record(ServerLog.Accepted run) {
        RunRecord record = targetOf(run).record(run.info().id());
        if (record == null) {
            throw ApiException.conflict("Run " + run.info().id() + " has not started yet");
        }
        return record;
    }

    /** The segment that is running now, or null. */
    public LiveRun live(String id) {
        return live.get(id);
    }

    public ServerLog log() {
        return log;
    }

    /** @param target an agent or graph that uses the run's store */
    private State state(ServerLog.Accepted run, Target target) {
        LiveRun running = live.get(run.info().id().value());
        if (running != null && running.isRunning()) {
            return new State("running", null);
        }
        RunRecord record = target.record(run.info().id());
        if (record == null) {
            RunId id = run.info().id();
            if (target.conversations() != null && target.conversations().exists(id)) {
                // The server stopped before the turn started, and its conversation went on.
                return new State("cancelled", null);
            }
            // A run that had started must not start again because its journal is gone.
            return new State(log.hasEvents(id.value()) ? DELETED : "interrupted", null);
        }
        String status = ServerJson.read(record.toJson()).at("/run/status").asText();
        // Not running here, so the process that ran it stopped.
        return new State(status.equals("running") ? "interrupted" : status, record);
    }

    /** What a paused run waits for, by call. Reading it writes nothing. */
    private Map<String, PendingDecision> pending(ServerLog.Accepted run) {
        String id = run.info().id().value();
        Map<String, PendingDecision> pending = new LinkedHashMap<>();
        synchronized (lock(id)) {
            if (!state(run, targetOf(run)).status().equals("awaiting_decision")) {
                return pending;
            }
            RunResult<?> result = targetOf(run).resume(
                    run.info().id(), List.of(), RunOptions.defaults());
            if (result instanceof RunResult.AwaitingDecision<?> waiting) {
                waiting.pending().forEach(call -> pending.put(call.callId(), call));
            }
        }
        return pending;
    }

    private static Decision decision(String user, PendingDecision call, JsonNode request) {
        String reason = request.path("reason").asText(null);
        return switch (request.path("outcome").asText()) {
            case "approve" -> new Decision(call.callId(), Decision.Outcome.APPROVED, user,
                    reason, null);
            case "reject" -> call.reject(user, reason);
            case "replace_arguments" -> {
                JsonNode arguments = request.get("arguments");
                if (arguments == null || arguments.isNull()) {
                    throw ApiException.badRequest("replace_arguments needs arguments");
                }
                yield call.replaceArguments(user, ServerJson.write(arguments));
            }
            default -> throw ApiException.badRequest(
                    "outcome is approve, reject or replace_arguments");
        };
    }

    /** Runs a segment on its own thread, which outlives the request that started it. */
    private LiveRun launch(Request request, ServerLog.Accepted run,
            Function<RunOptions, RunResult<?>> segment) {
        String id = run.info().id().value();
        if (live.size() >= maxRunning) {
            throw new ApiException(429, "too_many_runs",
                    "The server is running as many runs as it may; try again later");
        }
        LiveRun running = new LiveRun(run.info(), log);
        live.put(id, running);
        RunOptions options = RunOptions.defaults()
                // The owner, not whoever sent this request. A resumed run keeps its user anyway.
                .withUser(run.info().owner())
                .withTenant(run.info().tenant())
                .withConversation(run.conversation() == null
                        ? null
                        : new Caller(run.info().owner(), run.info().tenant())
                                .conversation(run.conversation()))
                .withEvents(running::add)
                .withCancellation(running.cancellation());
        Runnable body = () -> {
            Throwable failure = null;
            try {
                segment.apply(options);
            } catch (Throwable e) {
                failure = e;
                LOG.info("Run {} stopped with an error", id, e);
            } finally {
                running.finish(failure);
                live.remove(id, running);
            }
        };
        Runnable wrapped;
        try {
            wrapped = context.wrap(request, body);
        } catch (RuntimeException e) {
            LOG.warn("The run context of run {} failed; running without it", id, e);
            wrapped = body;
        }
        Thread.ofVirtual().name("langbraid-run-" + id).start(wrapped);
        return running;
    }

    /** Waits for a segment to begin, and refuses the request if it couldn't. */
    private void await(LiveRun running, ServerLog.Accepted run) {
        Throwable failure = running.awaitBegun(START_WAIT_SECONDS);
        switch (failure) {
            case null -> { }
            case ConversationBusyException e ->
                    throw busy(run.conversation(), e.run(), e.isPaused());
            case ConversationAccessException e -> throw ApiException.notFound();
            case MissingTurnException e -> throw new ApiException(409, "conversation_incomplete",
                    "Conversation " + run.conversation() + " can't continue: one of its runs was"
                            + " deleted. Delete it, or start another.");
            case ConflictException e when run.conversation() != null -> throw ApiException.conflict(
                    "Another turn of conversation " + run.conversation()
                            + " started at the same time");
            case ConflictException e -> throw ApiException.conflict(
                    "Run " + running.info().id() + " changed meanwhile");
            case ChangedAgentException e -> throw ApiException.conflict(
                    "The agent or graph has changed since run " + running.info().id()
                            + " started");
            case IllegalArgumentException e -> throw ApiException.badRequest(e.getMessage());
            default -> { }
        }
    }

    private Target targetOf(ServerLog.Accepted run) {
        Target target = targets.get(run.info().target());
        if (target == null) {
            throw ApiException.notFound();
        }
        return target;
    }

    private Object lock(String id) {
        return locks[Math.floorMod(id.hashCode(), LOCKS)];
    }
}
