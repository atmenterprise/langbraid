// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.event.RunEventJson;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.spikes.protocol.OrderGraph.Order;

/**
 * What a server does for both protocols: starts runs once per idempotency key, keeps each run's
 * events so a client can reconnect, checks who may read or decide, and resumes runs.
 *
 * <p>Events get a server-assigned ID, because {@code RunEvent.sequence} starts again at 0 when a
 * run resumes. A real server would keep the event log in the store, not in memory.
 */
final class Runs {

    static final ObjectMapper JSON = new ObjectMapper();

    /** A user who may not see a run gets the same answer as for a run that doesn't exist. */
    static final class NotFound extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NotFound(String id) {
            super("No run " + id);
        }
    }

    static final class Conflict extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Conflict(String message) {
            super(message);
        }
    }

    record Event(long id, String type, String json) {}

    /** The decision a client sends. The approver is never part of it. */
    record DecisionRequest(String callId, String outcome, String reason, String argumentsJson) {}

    static final class Run {
        final String owner;
        private final List<Event> events = new ArrayList<>();
        private volatile RunId id;
        private String status = "running";
        private List<PendingDecision> pending = List.of();
        private String outputJson;

        Run(String owner) {
            this.owner = owner;
        }

        String id() {
            return id.value();
        }

        synchronized String status() {
            return status;
        }

        synchronized List<PendingDecision> pending() {
            return pending;
        }

        synchronized String outputJson() {
            return outputJson;
        }

        synchronized void add(RunEvent event) {
            ObjectNode json = (ObjectNode) read(RunEventJson.write(event));
            long next = events.size() + 1;
            json.put("id", next);
            events.add(new Event(next, json.path("type").asText(), json.toString()));
            notifyAll();
        }

        synchronized void finish(RunResult<Order> result) {
            switch (result) {
                case RunResult.AwaitingDecision<Order> paused -> {
                    status = "awaiting_decision";
                    pending = paused.pending();
                }
                case RunResult.Completed<Order> done -> {
                    status = "completed";
                    outputJson = write(done.output());
                }
                case RunResult.LimitReached<Order> limit -> status = "limit_reached";
                case RunResult.Cancelled<Order> cancelled -> status = "cancelled";
            }
            notifyAll();
        }

        synchronized void fail() {
            status = "failed";
            notifyAll();
        }

        synchronized void resuming() {
            status = "running";
            pending = List.of();
        }

        /**
         * Waits for events after {@code lastId}. Returns an empty list when there are none and
         * the run is no longer running.
         *
         * <p>Text deltas of a message that has completed are replaced by one {@code text} event
         * holding the whole text, so a client that reconnects late gets the final text once.
         */
        synchronized List<Event> after(long lastId, boolean live) throws InterruptedException {
            while (events.size() <= lastId && status.equals("running")) {
                wait(30_000);
            }
            List<Event> found = events.subList((int) Math.min(lastId, events.size()), events.size());
            return live ? List.copyOf(found) : collapse(found);
        }

        private static List<Event> collapse(List<Event> found) {
            Set<String> completed = found.stream()
                    .filter(e -> e.type().equals("message_completed"))
                    .map(e -> operation(e.json()))
                    .collect(Collectors.toSet());
            Map<String, StringBuilder> texts = new LinkedHashMap<>();
            List<Event> result = new ArrayList<>();
            for (Event event : found) {
                if (event.type().equals("text_delta")) {
                    String call = operation(event.json());
                    if (completed.contains(call)) {
                        texts.computeIfAbsent(call, c -> new StringBuilder())
                                .append(read(event.json()).path("text").asText());
                        continue;
                    }
                }
                if (event.type().equals("message_completed")) {
                    String call = operation(event.json());
                    if (texts.containsKey(call)) {
                        ObjectNode text = JSON.createObjectNode()
                                .put("type", "text")
                                .put("id", event.id())
                                .put("operation", call)
                                .put("text", texts.remove(call).toString());
                        result.add(new Event(event.id(), "text", text.toString()));
                    }
                }
                result.add(event);
            }
            return result;
        }
    }

    /** Nested agents' events carry their own run ID, so an operation ID is unique only with it. */
    private static String operation(String eventJson) {
        com.fasterxml.jackson.databind.JsonNode json = read(eventJson);
        return json.path("runId").asText() + "/" + json.path("operationId").asText();
    }

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final Graph<Order> graph = OrderGraph.build(store);
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, Run> byKey = new HashMap<>();
    private final AtomicInteger started = new AtomicInteger();

    /** How many runs were really started, however often clients asked. */
    int started() {
        return started.get();
    }

    /** The ID of the only run, for the spike's checks. */
    String onlyRun() {
        if (runs.size() != 1) {
            throw new IllegalStateException(runs.size() + " runs");
        }
        return runs.keySet().iterator().next();
    }

    /** How many events the run has, leaving out one type, for the spike's checks. */
    long eventCount(String id, String except) {
        Run run = runs.get(id);
        synchronized (run) {
            return run.events.stream().filter(e -> !e.type().equals(except)).count();
        }
    }

    /** Starts a run, or returns the one this user already started with this key. */
    Run start(String user, String idempotencyKey, Order input) {
        Run run;
        synchronized (byKey) {
            String key = user + "\n" + idempotencyKey;
            Run existing = byKey.get(key);
            if (existing != null) {
                return existing;
            }
            run = new Run(user);
            byKey.put(key, run);
        }
        started.incrementAndGet();
        CompletableFuture<RunId> id = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                run.finish(graph.run(input, RunOptions.defaults().withEvents(event -> {
                    if (run.id == null) {
                        run.id = event.header().runId();
                        runs.put(run.id(), run);
                        id.complete(run.id);
                    }
                    run.add(event);
                })));
            } catch (RuntimeException e) {
                run.fail();
                id.completeExceptionally(e);
            }
        });
        id.orTimeout(10, TimeUnit.SECONDS).join();
        return run;
    }

    Run get(String user, String id) {
        Run run = runs.get(id);
        if (run == null || !run.owner.equals(user)) {
            throw new NotFound(id);
        }
        return run;
    }

    /**
     * Resumes a paused run with decisions made by {@code user}. The approver comes from the
     * authenticated user, never from the request.
     */
    Run decide(String user, String id, List<DecisionRequest> requests) {
        Run run = get(user, id);
        List<Decision> decisions;
        synchronized (run) {
            if (!run.status.equals("awaiting_decision")) {
                throw new Conflict("Run " + id + " is " + run.status + ", not awaiting a decision");
            }
            Set<String> pending = run.pending.stream()
                    .map(PendingDecision::callId)
                    .collect(Collectors.toSet());
            decisions = new ArrayList<>();
            for (DecisionRequest request : requests) {
                if (!pending.contains(request.callId())) {
                    throw new Conflict("Nothing in run " + id + " awaits " + request.callId());
                }
                decisions.add(new Decision(request.callId(),
                        Decision.Outcome.valueOf(request.outcome().toUpperCase()), user,
                        request.reason(), request.argumentsJson()));
            }
            run.resuming();
        }
        Thread.ofVirtual().start(() -> {
            try {
                run.finish(graph.resume(run.id, decisions,
                        RunOptions.defaults().withEvents(run::add)));
            } catch (RuntimeException e) {
                run.fail();
            }
        });
        return run;
    }

    String record(String user, String id) {
        Run run = get(user, id);
        return graph.runRecord(run.id).toJson();
    }

    static String pendingJson(List<PendingDecision> pending) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (PendingDecision p : pending) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("callId", p.callId());
            item.put("step", p.toolName());
            item.put("arguments", read(p.argumentsJson()));
            item.put("reason", p.reason().name().toLowerCase());
            list.add(item);
        }
        return write(list);
    }

    static com.fasterxml.jackson.databind.JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
