// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;

/**
 * Runs the v0.2.0 M3 exit scenario over both protocols: start a run, stream it, lose the
 * connection, retry the start, reconnect, let another user try to read and approve it, approve
 * it, and read the result. The clients use plain HTTP, as a Python client would.
 */
public final class ProtocolSpike {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    private static final String INPUT =
            "{\"request\":\"40 blue lamps for Leeds\",\"draft\":\"\",\"sentTo\":\"\"}";

    private static final Map<String, Map<String, String>> RESULTS = new LinkedHashMap<>();

    private ProtocolSpike() {}

    public static void main(String[] args) throws Exception {
        Runs ownRuns = new Runs();
        try (OwnHttpServer own = new OwnHttpServer(ownRuns)) {
            ownApi(own.baseUrl(), ownRuns);
        }
        int sentAfterOwn = OrderGraph.SENT.get();
        Runs a2aRuns = new Runs();
        try (A2aServer a2a = new A2aServer(a2aRuns)) {
            a2a(a2a.url(), a2aRuns, sentAfterOwn);
        }

        System.out.println("\n== Comparison");
        List<String> checks = new ArrayList<>(RESULTS.get("own").keySet());
        RESULTS.get("a2a").keySet().stream().filter(k -> !checks.contains(k)).forEach(checks::add);
        System.out.printf("%-34s | %-44s | %s%n", "check", "own HTTP API", "A2A");
        for (String check : checks) {
            System.out.printf("%-34s | %-44s | %s%n", check,
                    RESULTS.get("own").getOrDefault(check, "-"),
                    RESULTS.get("a2a").getOrDefault(check, "-"));
        }
        System.exit(0);
    }

    // ---------------------------------------------------------------- own HTTP API

    private static void ownApi(String base, Runs runs) throws Exception {
        System.out.println("== Own HTTP API at " + base);
        Map<String, String> r = new LinkedHashMap<>();
        RESULTS.put("own", r);
        String key = UUID.randomUUID().toString();

        HttpResponse<String> started = HTTP.send(post(base + "/v1/runs", "alice", key,
                "{\"input\":" + INPUT + "}"), HttpResponse.BodyHandlers.ofString());
        String id = Runs.read(started.body()).path("id").asText();
        System.out.println("start -> " + started.statusCode() + " " + started.body());

        List<Sse> first = read(get(base + "/v1/runs/" + id + "/events", "alice", null),
                e -> e.event().equals("step_finished"), Duration.ofSeconds(5));
        String lastId = first.getLast().id();
        System.out.println("stream 1: " + summary(first) + " -> dropped after id " + lastId);

        HttpResponse<String> retried = HTTP.send(post(base + "/v1/runs", "alice", key,
                "{\"input\":" + INPUT + "}"), HttpResponse.BodyHandlers.ofString());
        System.out.println("retry start -> " + retried.statusCode() + " " + retried.body());
        r.put("retried start, same run", String.valueOf(
                Runs.read(retried.body()).path("id").asText().equals(id)));
        r.put("runs started", String.valueOf(runs.started()));

        int bobReads = HTTP.send(get(base + "/v1/runs/" + id, "bob", null),
                HttpResponse.BodyHandlers.ofString()).statusCode();
        int bobStreams = HTTP.send(get(base + "/v1/runs/" + id + "/events", "bob", null),
                HttpResponse.BodyHandlers.ofString()).statusCode();
        r.put("other user reads / streams", bobReads + " / " + bobStreams);

        Thread.sleep(1500); // The run carries on while nobody listens, and pauses.
        List<Sse> second = read(get(base + "/v1/runs/" + id + "/events", "alice", lastId),
                e -> e.event().equals("end"), Duration.ofSeconds(5));
        System.out.println("stream 2 (Last-Event-ID " + lastId + "): " + summary(second));
        r.put("stream ends at pause", lastEnd.equals("client stopped") ? "yes, end event" : lastEnd);
        r.put("reconnect resumes after last ID", String.valueOf(
                Long.parseLong(second.getFirst().id()) == Long.parseLong(lastId) + 1));
        r.put("events lost or repeated", String.valueOf(lostOrRepeated(first, second)));
        JsonNode paused = Runs.read(second.getLast().data());
        String callId = paused.path("pending").get(0).path("callId").asText();
        r.put("pause visible as", "end event: status " + paused.path("status").asText());

        List<Sse> late = read(get(base + "/v1/runs/" + id + "/events", "alice", "1"),
                e -> e.event().equals("end"), Duration.ofSeconds(5));
        r.put("late reconnect gets whole text", String.valueOf(late.stream()
                .anyMatch(e -> e.event().equals("text"))
                && late.stream().noneMatch(e -> e.event().equals("text_delta"))));

        String decision = "{\"decidedBy\":\"mallory\",\"decisions\":[{\"callId\":\"" + callId
                + "\",\"outcome\":\"approved\"}]}";
        int bobDecides = HTTP.send(post(base + "/v1/runs/" + id + "/decisions", "bob", null,
                decision), HttpResponse.BodyHandlers.ofString()).statusCode();
        r.put("other user approves", String.valueOf(bobDecides));
        HttpResponse<String> approved = HTTP.send(post(base + "/v1/runs/" + id + "/decisions",
                "alice", null, decision), HttpResponse.BodyHandlers.ofString());
        System.out.println("approve -> " + approved.statusCode() + " " + approved.body());

        String afterApproval = second.getLast().id() == null
                ? second.get(second.size() - 2).id()
                : second.getLast().id();
        List<Sse> third = read(get(base + "/v1/runs/" + id + "/events", "alice", afterApproval),
                e -> e.event().equals("end"), Duration.ofSeconds(5));
        System.out.println("stream 3: " + summary(third));
        r.put("bytes streamed, whole run", String.valueOf(bytes(first) + bytes(second) + bytes(third)));
        r.put("final status", Runs.read(third.getLast().data()).path("status").asText());

        int again = HTTP.send(post(base + "/v1/runs/" + id + "/decisions", "alice", null,
                decision), HttpResponse.BodyHandlers.ofString()).statusCode();
        r.put("same decision sent twice", String.valueOf(again));

        HttpResponse<String> record = HTTP.send(get(base + "/v1/runs/" + id + "/record",
                "alice", null), HttpResponse.BodyHandlers.ofString());
        r.put("run record", record.statusCode() + ", " + record.body().length() + " bytes");
        r.put("approver in run record", decidedBy(record.body()));
        r.put("send step ran", OrderGraph.SENT.get() + " time(s)");
    }

    // ---------------------------------------------------------------- A2A

    private static void a2a(String url, Runs runs, int sentBefore) throws Exception {
        System.out.println("\n== A2A at " + url);
        Map<String, String> r = new LinkedHashMap<>();
        RESULTS.put("a2a", r);
        String messageId = UUID.randomUUID().toString();
        String start = sendStreaming(messageId, null, Map.of("input", Runs.read(INPUT)));
        System.out.println("request: " + start);

        List<Sse> first = read(post(url, "alice", null, start),
                e -> e.data().contains("step_finished"), Duration.ofSeconds(5));
        String taskId = taskId(first);
        System.out.println("stream 1: " + a2aSummary(first) + " -> dropped");

        List<Sse> retry = read(post(url, "alice", null, start), e -> true, Duration.ofSeconds(5));
        String retryTask = taskId(retry);
        r.put("retried start, same run", "task " + (retryTask.equals(taskId) ? "same" : "NEW")
                + ", run " + (runs.started() == 1 ? "same" : "NEW"));
        r.put("runs started", String.valueOf(runs.started()));

        String bobGet = HTTP.send(post(url, "bob", null, rpc("GetTask",
                        ProtoUtils.ToProto.getTaskRequest(new TaskQueryParams(taskId)))),
                HttpResponse.BodyHandlers.ofString()).body();
        List<Sse> bobSub = read(post(url, "bob", null, rpc("SubscribeToTask",
                        ProtoUtils.ToProto.subscribeToTaskRequest(new TaskIdParams(taskId)))),
                e -> true, Duration.ofSeconds(2));
        r.put("other user reads / streams", error(bobGet) + " / "
                + (bobSub.isEmpty() ? "nothing" : error(bobSub.getFirst().data())));

        Thread.sleep(1500);
        List<Sse> second = read(post(url, "alice", null, rpc("SubscribeToTask",
                        ProtoUtils.ToProto.subscribeToTaskRequest(new TaskIdParams(taskId)))),
                e -> e.data().contains("TASK_STATE_INPUT_REQUIRED") && !e.data().contains("\"task\""),
                Duration.ofSeconds(3));
        System.out.println("stream 2 (SubscribeToTask): " + a2aSummary(second));
        r.put("stream ends at pause", lastEnd);
        JsonNode snapshot = Runs.read(second.getFirst().data()).path("result").path("task");
        java.util.Set<String> before = messageIds(first);
        java.util.Set<String> repeated = new java.util.HashSet<>();
        java.util.Set<String> all = new java.util.HashSet<>(before);
        for (JsonNode m : snapshot.path("history")) {
            if (m.path("metadata").has("langbraid.event")) {
                String seenId = m.path("messageId").asText();
                if (before.contains(seenId)) {
                    repeated.add(seenId);
                }
                all.add(seenId);
            }
        }
        long total = countEvents(runs);
        r.put("reconnect resumes after last ID", "no: SSE IDs restart at 0; snapshot of "
                + snapshot.path("history").size() + " messages first");
        r.put("events lost or repeated", "lost " + (total - all.size()) + ", repeated "
                + repeated.size() + " of " + total + " (dedupe by messageId)");
        JsonNode pausedStatus = snapshot.path("status");
        String callId = pausedStatus.path("message").path("parts").get(0).path("data")
                .path("pending").get(0).path("callId").asText();
        r.put("pause visible as", pausedStatus.path("state").asText() + " + data part");
        StringBuilder text = new StringBuilder();
        snapshot.path("artifacts").get(0).path("parts").forEach(p -> text.append(p.path("text").asText()));
        r.put("late reconnect gets whole text", "yes, as " + snapshot.path("artifacts").get(0)
                .path("parts").size() + " artifact parts: \"" + text + "\"");

        Map<String, Object> decision = Map.of("decidedBy", "mallory", "decisions",
                List.of(Map.of("callId", callId, "outcome", "approved")));
        List<Sse> bobDecides = read(post(url, "bob", null,
                sendStreaming(UUID.randomUUID().toString(), taskId, decision)), e -> true,
                Duration.ofSeconds(2));
        r.put("other user approves", bobDecides.isEmpty() ? "nothing" : error(bobDecides.getFirst().data()));

        List<Sse> third = read(post(url, "alice", null,
                        sendStreaming(UUID.randomUUID().toString(), taskId, decision)),
                e -> e.data().contains("TASK_STATE_COMPLETED") || e.data().contains("TASK_STATE_FAILED"),
                Duration.ofSeconds(5));
        System.out.println("stream 3 (decision message): " + a2aSummary(third));
        r.put("bytes streamed, whole run", bytes(first) + bytes(second) + bytes(third)
                + " (stream 2 is the snapshot)");
        r.put("final status", third.isEmpty() ? "nothing" : state(third.getLast().data()));

        List<Sse> again = read(post(url, "alice", null,
                        sendStreaming(UUID.randomUUID().toString(), taskId, decision)), e -> true,
                Duration.ofSeconds(2));
        r.put("same decision sent twice", again.isEmpty() ? "nothing" : error(again.getFirst().data()));

        String task = HTTP.send(post(url, "alice", null, rpc("GetTask",
                        ProtoUtils.ToProto.getTaskRequest(new TaskQueryParams(taskId)))),
                HttpResponse.BodyHandlers.ofString()).body();
        r.put("run record", "not in A2A; GetTask is " + task.length() + " bytes of task");
        r.put("approver in run record", decidedBy(runs.record("alice", runId(runs)))
                + " (read from the server directly)");
        r.put("send step ran", (OrderGraph.SENT.get() - sentBefore) + " time(s)");
    }

    // ---------------------------------------------------------------- helpers

    record Sse(String id, String event, String data) {}

    /** How the last stream read ended: by the server, by the client, or by timing out. */
    private static String lastEnd = "";


    private static long bytes(List<Sse> events) {
        return events.stream().mapToLong(e -> e.data().length()).sum();
    }

    /** Reads server-sent events until {@code stop} matches, the stream ends, or time runs out. */
    private static List<Sse> read(HttpRequest request, Predicate<Sse> stop, Duration timeout)
            throws Exception {
        HttpResponse<InputStream> response =
                HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        List<Sse> events = new CopyOnWriteArrayList<>();
        InputStream body = response.body();
        if (response.statusCode() != 200
                || !response.headers().firstValue("Content-Type").orElse("").contains("event-stream")) {
            String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
            events.add(new Sse(null, "json " + response.statusCode(), text));
            return events;
        }
        boolean[] stopped = new boolean[1];
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(body, StandardCharsets.UTF_8))) {
                String id = null;
                String event = "message";
                StringBuilder data = new StringBuilder();
                String line;
                while ((line = lines.readLine()) != null) {
                    if (line.isEmpty()) {
                        Sse sse = new Sse(id, event, data.toString());
                        events.add(sse);
                        if (stop.test(sse)) {
                            stopped[0] = true;
                            return;
                        }
                        id = null;
                        event = "message";
                        data.setLength(0);
                    } else if (line.startsWith("id: ")) {
                        id = line.substring(4);
                    } else if (line.startsWith("event: ")) {
                        event = line.substring(7);
                    } else if (line.startsWith("data: ")) {
                        data.append(line.substring(6));
                    }
                }
            } catch (Exception e) {
                // Closed by us.
            }
        });
        boolean finished = reader.join(timeout);
        lastEnd = stopped[0] ? "client stopped" : finished ? "server closed" : "still open after "
                + timeout.toSeconds() + "s";
        body.close();
        reader.join(Duration.ofSeconds(1));
        return events;
    }

    private static HttpRequest post(String url, String user, String key, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + user)
                .header("Content-Type", "application/json")
                .header("A2A-Version", "1.0")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        return b.build();
    }

    private static HttpRequest get(String url, String user, String lastEventId) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + user)
                .header("Accept", "text/event-stream, application/json");
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        return b.GET().build();
    }

    private static String sendStreaming(String messageId, String taskId, Object data) {
        Message message = Message.builder()
                .role(Message.Role.ROLE_USER)
                .messageId(messageId)
                .taskId(taskId)
                .parts(new DataPart(Runs.JSON.convertValue(data, Map.class)))
                .build();
        return rpc("SendStreamingMessage", ProtoUtils.ToProto.sendMessageRequest(
                new MessageSendParams(message, null, null)));
    }

    private static String rpc(String method, com.google.protobuf.MessageOrBuilder params) {
        return JSONRPCUtils.toJsonRPCRequest(UUID.randomUUID().toString(), method, params);
    }

    private static String summary(List<Sse> events) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        events.forEach(e -> counts.merge(e.event(), 1, Integer::sum));
        return events.size() + " events " + counts + ", ids "
                + (events.isEmpty() ? "-" : events.getFirst().id() + ".." + events.getLast().id());
    }

    private static String a2aSummary(List<Sse> events) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Sse e : events) {
            JsonNode result = Runs.read(e.data()).path("result");
            String kind = result.fieldNames().hasNext() ? result.fieldNames().next() : "error";
            counts.merge(kind, 1, Integer::sum);
        }
        return events.size() + " events " + counts + ", SSE ids "
                + (events.isEmpty() ? "-" : events.getFirst().id() + ".." + events.getLast().id());
    }

    private static String taskId(List<Sse> events) {
        JsonNode result = Runs.read(events.getFirst().data()).path("result");
        return result.has("task")
                ? result.path("task").path("id").asText()
                : result.elements().next().path("taskId").asText();
    }

    private static long langbraidEvents(List<Sse> events) {
        long count = 0;
        for (Sse e : events) {
            JsonNode result = Runs.read(e.data()).path("result");
            if (result.path("statusUpdate").path("status").path("message").path("metadata")
                    .has("langbraid.event")) {
                count++;
            }
        }
        return count;
    }

    /** Whether the event IDs of two streams, one after the other, have a gap or a repeat. */
    private static boolean lostOrRepeated(List<Sse> first, List<Sse> second) {
        long expected = 1;
        for (List<Sse> stream : List.of(first, second)) {
            for (Sse e : stream) {
                if (e.id() == null) {
                    continue;
                }
                if (Long.parseLong(e.id()) != expected) {
                    return true;
                }
                expected++;
            }
        }
        return false;
    }

    private static java.util.Set<String> messageIds(List<Sse> events) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (Sse e : events) {
            JsonNode message = Runs.read(e.data()).path("result").path("statusUpdate")
                    .path("status").path("message");
            if (message.path("metadata").has("langbraid.event")) {
                ids.add(message.path("messageId").asText());
            }
        }
        return ids;
    }

    private static String runId(Runs runs) {
        return runs.onlyRun();
    }

    private static long countEvents(Runs runs) {
        return runs.eventCount(runs.onlyRun(), "text_delta");
    }

    private static String error(String json) {
        JsonNode node = Runs.read(json);
        return node.has("error")
                ? "error " + node.path("error").path("code").asText() + " "
                        + node.path("error").path("message").asText()
                : "ok: " + json.substring(0, Math.min(80, json.length()));
    }

    private static String state(String json) {
        JsonNode result = Runs.read(json).path("result");
        JsonNode status = result.has("task") ? result.path("task").path("status")
                : result.path("statusUpdate").path("status");
        return status.path("state").asText();
    }

    private static String decidedBy(String recordJson) {
        List<String> found = new ArrayList<>();
        Runs.read(recordJson).findValues("decidedBy").forEach(v -> found.add(v.asText()));
        return String.join(", ", found);
    }
}
