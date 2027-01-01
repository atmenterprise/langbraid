// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.event.RunEventJson;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;

/**
 * A run segment that this server process is running: its events so far, kept and not, and the
 * streams waiting for more.
 *
 * <p>Every event but a text or reasoning delta is kept in the server log as soon as it arrives.
 * Deltas stay in memory until their message completes. Then a {@code text} event, and a
 * {@code reasoning} event if there was reasoning, are kept with the whole text, and the deltas
 * are dropped. A client that reconnects later gets the text once, and a client that saw some of
 * the deltas replaces them with it.
 */
public final class LiveRun {

    private static final Logger LOG = LoggerFactory.getLogger(LiveRun.class);

    /** One event, with its ID, as a client is sent it. */
    public record Event(EventId id, String type, String json) {}

    private final RunInfo info;
    private final ServerLog log;
    private final Cancellation cancellation = new Cancellation();
    private final List<Event> events = new ArrayList<>();
    private final Map<String, StringBuilder> texts = new HashMap<>();
    private final Map<String, StringBuilder> reasoning = new HashMap<>();
    private final CompletableFuture<Void> begun = new CompletableFuture<>();
    private final CompletableFuture<Void> ended = new CompletableFuture<>();
    private long nextKept;
    private int nextDelta = 1;
    private boolean running = true;
    private boolean added;
    private Throwable failure;

    LiveRun(RunInfo info, ServerLog log) {
        this.info = info;
        this.log = log;
        String id = info.id().value();
        for (ObjectNode event : log.events(id)) {
            events.add(new Event(EventId.parse(event.path("id").asText()),
                    event.path("type").asText(), ServerJson.write(event)));
        }
        nextKept = log.nextEventId(id);
    }

    RunInfo info() {
        return info;
    }

    Cancellation cancellation() {
        return cancellation;
    }

    public synchronized boolean isRunning() {
        return running;
    }

    /** Takes an event from the run. Called from the run's threads. */
    synchronized void add(RunEvent event) {
        ObjectNode json = (ObjectNode) ServerJson.read(RunEventJson.write(event));
        String type = json.path("type").asText();
        String operation = json.path("runId").asText() + "/" + json.path("operationId").asText();
        switch (type) {
            case "text_delta", "reasoning_delta" -> {
                (type.equals("text_delta") ? texts : reasoning)
                        .computeIfAbsent(operation, o -> new StringBuilder())
                        .append(json.path("text").asText());
                EventId id = new EventId(nextKept - 1, nextDelta++);
                json.put("id", id.toString());
                events.add(new Event(id, type, ServerJson.write(json)));
            }
            case "attempt_discarded" -> {
                dropDeltas(operation);
                keep(json);
            }
            case "message_completed" -> {
                keepWhole("reasoning", reasoning.remove(operation), json);
                keepWhole("text", texts.remove(operation), json);
                dropDeltas(operation);
                keep(json);
            }
            default -> keep(json);
        }
        added = true;
        begun.complete(null);
        notifyAll();
    }

    /** Ends the segment. {@code failure} is what the run threw, if anything. */
    synchronized void finish(Throwable failure) {
        this.failure = failure;
        running = false;
        begun.complete(null);
        ended.complete(null);
        notifyAll();
    }

    /**
     * Waits until the run has written its first event or ended, and returns what it threw
     * before writing anything, if it did.
     */
    Throwable awaitBegun(long seconds) {
        try {
            begun.get(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException e) {
            // Still starting; the client can follow the run's events.
        }
        synchronized (this) {
            return added ? null : failure;
        }
    }

    /**
     * Waits up to {@code millis} until the segment has ended. It waits without holding a lock:
     * on Java 21, a virtual thread that waits in a synchronized method blocks the others.
     */
    public void awaitEnd(long millis) throws InterruptedException {
        try {
            ended.get(millis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException e) {
            // Still running.
        }
    }

    /**
     * The events after {@code after}. If there are none, waits up to {@code millis} for more
     * while the run runs.
     */
    public synchronized List<Event> after(EventId after, long millis) throws InterruptedException {
        long until = System.currentTimeMillis() + millis;
        while (true) {
            List<Event> found = new ArrayList<>();
            for (Event event : events) {
                if (event.id().compareTo(after) > 0) {
                    found.add(event);
                }
            }
            long left = until - System.currentTimeMillis();
            if (!found.isEmpty() || !running || left <= 0) {
                return found;
            }
            wait(left);
        }
    }

    private void keepWhole(String type, StringBuilder text, ObjectNode completed) {
        if (text == null || text.isEmpty()) {
            return;
        }
        ObjectNode whole = ServerJson.object()
                .put("version", completed.path("version").asText())
                .put("runId", completed.path("runId").asText())
                .put("sequence", completed.path("sequence").asLong())
                .put("at", completed.path("at").asText())
                .put("operationId", completed.path("operationId").asText())
                .put("type", type)
                .put("text", text.toString());
        keep(whole);
    }

    private void dropDeltas(String operation) {
        texts.remove(operation);
        reasoning.remove(operation);
        events.removeIf(event -> event.id().delta() > 0
                && operation.equals(operationOf(event.json())));
    }

    private static String operationOf(String json) {
        var node = ServerJson.read(json);
        return node.path("runId").asText() + "/" + node.path("operationId").asText();
    }

    private void keep(ObjectNode json) {
        EventId id = new EventId(nextKept, 0);
        json.put("id", id.toString());
        try {
            log.add(info.id().value(), nextKept, json);
            nextKept++;
            nextDelta = 1;
        } catch (RuntimeException e) {
            // The run goes on. Streams get the event as if it were a delta, and a client that
            // reconnects after a restart misses it.
            LOG.warn("Could not keep an event of run {}", info.id(), e);
            id = new EventId(nextKept - 1, nextDelta++);
            json.put("id", id.toString());
        }
        events.add(new Event(id, json.path("type").asText(), ServerJson.write(json)));
    }
}
