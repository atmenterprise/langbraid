// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashSet;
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
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.record.RunRecord;
import uk.appsthatmatter.langbraid.core.run.ChangedAgentException;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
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

    public ArrayNode targets(String user) {
        ArrayNode list = ServerJson.array();
        targets.values().stream()
                .filter(target -> access.canStart(user, target.name()))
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
    public Started start(Request request, String user, String key, JsonNode body) {
        String name = body.path("target").asText(null);
        Target target = name == null ? null : targets.get(name);
        if (target == null || !access.canStart(user, name)) {
            throw ApiException.badRequest("No agent or graph called " + name);
        }
        String input = target.input(body.get("input"));
        ServerLog.Accepted run = new ServerLog.Accepted(
                new RunInfo(RunId.random(), name, user), input,
                ServerLog.hash(name + "\n" + input));
        if (key != null) {
            ServerLog.Accepted first = log.claim(user, key, run);
            if (!first.requestHash().equals(run.requestHash())) {
                throw new ApiException(422, "idempotency_key_reused",
                        "The idempotency key was used for a different request");
            }
            if (first != run) {
                // A retry. Start the run only if the server stopped before it could.
                log.accept(first);
                String id = first.info().id().value();
                LiveRun restarted = null;
                synchronized (lock(id)) {
                    Target firstTarget = targetOf(first);
                    if (!live.containsKey(id) && firstTarget.record(first.info().id()) == null) {
                        restarted = launch(request, first, options -> firstTarget.start(
                                first.inputJson(), options.withRunId(first.info().id())));
                    }
                }
                if (restarted != null) {
                    await(restarted);
                }
                return new Started(false, describe(first));
            }
        }
        log.accept(run);
        LiveRun started;
        String id = run.info().id().value();
        synchronized (lock(id)) {
            // A retry with the same key may have started it since the key was claimed.
            boolean begun = key != null
                    && (live.containsKey(id) || target.record(run.info().id()) != null);
            started = begun ? live.get(id) : launch(request, run,
                    options -> target.start(input, options.withRunId(run.info().id())));
        }
        if (started != null) {
            await(started);
        }
        return new Started(true, describe(run));
    }

    /**
     * Returns the run if the user may see it.
     *
     * @throws ApiException 404 if there is no such run or the user may not see it
     */
    public ServerLog.Accepted visible(String user, String id) {
        ServerLog.Accepted run = accepted.get(id);
        if (run == null) {
            run = log.accepted(id);
            if (run == null || !targets.containsKey(run.info().target())) {
                throw ApiException.notFound();
            }
            accepted.put(id, run);
        }
        if (!access.canRead(user, run.info())) {
            throw ApiException.notFound();
        }
        return run;
    }

    /** The run's status, with what it waits for, its output or why it stopped. */
    public ObjectNode describe(ServerLog.Accepted run) {
        String id = run.info().id().value();
        ObjectNode json = ServerJson.object()
                .put("id", id)
                .put("target", run.info().target());
        State state = state(run);
        json.put("status", state.status());
        if (state.status().equals("awaiting_decision")) {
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
    public ObjectNode decide(Request request, String user, String id, JsonNode body) {
        ServerLog.Accepted run = visible(user, id);
        if (!access.canDecide(user, run.info())) {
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
                decisions.add(decision(user, call, asked));
            }
            started = launch(request, run,
                    options -> target.resume(run.info().id(), decisions, options));
        }
        await(started);
        return describe(run);
    }

    /** Continues a run that was running when the server stopped. */
    public ObjectNode resume(Request request, String user, String id) {
        ServerLog.Accepted run = visible(user, id);
        if (!access.canResume(user, run.info())) {
            throw ApiException.forbidden();
        }
        Target target = targetOf(run);
        LiveRun started;
        synchronized (lock(id)) {
            State state = state(run);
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
        await(started);
        return describe(run);
    }

    /** Asks a running run to stop. It ends as cancelled at its next safe point. */
    public ObjectNode cancel(String user, String id) {
        ServerLog.Accepted run = visible(user, id);
        if (!access.canCancel(user, run.info())) {
            throw ApiException.forbidden();
        }
        LiveRun running = live.get(id);
        if (running == null || !running.isRunning()) {
            throw ApiException.conflict("Run " + id + " is not running");
        }
        running.cancellation().cancel();
        return describe(run);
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

    private State state(ServerLog.Accepted run) {
        LiveRun running = live.get(run.info().id().value());
        if (running != null && running.isRunning()) {
            return new State("running", null);
        }
        RunRecord record = targetOf(run).record(run.info().id());
        if (record == null) {
            return new State("interrupted", null);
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
            if (!state(run).status().equals("awaiting_decision")) {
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
    private static void await(LiveRun running) {
        Throwable failure = running.awaitBegun(START_WAIT_SECONDS);
        switch (failure) {
            case null -> { }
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
