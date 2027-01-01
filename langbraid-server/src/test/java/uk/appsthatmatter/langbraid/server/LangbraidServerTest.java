// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.journal.ConflictException;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

class LangbraidServerTest {

    private static final String ORDER =
            "{\"target\":\"orders\",\"input\":{\"item\":\"tea\",\"draft\":\"\",\"notes\":[]}}";
    private static final Authenticator USERS =
            Authenticator.tokens(Map.of("alice-token", "alice", "bob-token", "bob"));

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final List<LangbraidServer> servers = new ArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(LangbraidServer::close);
    }

    @Test
    void refusesToListenOnTheNetworkWithoutAnAuthenticator() {
        Orders orders = new Orders(store, 0);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> LangbraidServer.builder().graph(orders.graph).bind("0.0.0.0", 0).start());
        assertTrue(e.getMessage().contains("authenticator"), e.getMessage());
    }

    @Test
    void refusesRequestsThatAreNotAuthenticated() {
        LangbraidServer server = start(new Orders(store, 0), store, RunAccess.OWNER_ONLY);

        assertEquals(401, new Http(server.uri(), null).get("/v1/targets").status());
        assertEquals(401, new Http(server.uri(), "mallory-token").post("/v1/runs", ORDER).status());
        assertEquals(200, new Http(server.uri(), null).get("/v1/openapi.json").status());
    }

    @Test
    void startsARunOncePerUserAndIdempotencyKey() {
        Orders orders = new Orders(store, 0);
        LangbraidServer server = start(orders, store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");

        Http.Response first = alice.post("/v1/runs", ORDER, "Idempotency-Key", "k1");
        Http.Response retried = alice.post("/v1/runs", ORDER, "Idempotency-Key", "k1");

        assertEquals(201, first.status(), first.body());
        assertEquals(200, retried.status(), retried.body());
        assertEquals(first.json().path("id"), retried.json().path("id"));
        Http.Response changed = alice.post("/v1/runs",
                ORDER.replace("tea", "coffee"), "Idempotency-Key", "k1");
        assertEquals(422, changed.status(), changed.body());
        Http.Response bobs = new Http(server.uri(), "bob-token")
                .post("/v1/runs", ORDER, "Idempotency-Key", "k1");
        assertEquals(201, bobs.status());
        assertNotEquals(first.json().path("id"), bobs.json().path("id"));
        awaitStatus(alice, first.json().path("id").asText(), "awaiting_decision");
        assertEquals(2, orders.started());
    }

    @Test
    void hidesOneUsersRunsFromAnother() {
        LangbraidServer server = start(new Orders(store, 0), store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");
        Http bob = new Http(server.uri(), "bob-token");
        String run = alice.post("/v1/runs", ORDER).json().path("id").asText();
        JsonNode paused = awaitStatus(alice, run, "awaiting_decision");
        String decision = "{\"decisions\":[{\"callId\":\""
                + paused.at("/pending/0/callId").asText() + "\",\"outcome\":\"approve\"}]}";

        for (String path : List.of("", "/events", "/decisions", "/record", "/timeline", "/graph")) {
            assertEquals(404, bob.get("/v1/runs/" + run + path).status(), path);
        }
        assertEquals(404, bob.post("/v1/runs/" + run + "/decisions", decision).status());
        assertEquals(404, bob.post("/v1/runs/" + run + "/resume", "").status());
        assertEquals(404, bob.post("/v1/runs/" + run + "/cancel", "").status());
        assertEquals(404, bob.get("/v1/runs/" + RunId.random()).status(),
                "a run that doesn't exist looks the same");
        assertEquals("awaiting_decision", alice.get("/v1/runs/" + run).json()
                .path("status").asText(), "nothing bob did changed the run");
    }

    @Test
    void refusesUsersWhoMayReadARunButNotDecide() {
        RunAccess readers = new RunAccess() {
            @Override
            public boolean canRead(String user, RunInfo run) {
                return true;
            }
        };
        LangbraidServer server = start(new Orders(store, 0), store, readers);
        Http alice = new Http(server.uri(), "alice-token");
        Http bob = new Http(server.uri(), "bob-token");
        String run = alice.post("/v1/runs", ORDER).json().path("id").asText();
        JsonNode paused = awaitStatus(alice, run, "awaiting_decision");

        assertEquals(200, bob.get("/v1/runs/" + run + "/record").status());
        Http.Response refused = bob.post("/v1/runs/" + run + "/decisions",
                "{\"decisions\":[{\"callId\":\"" + paused.at("/pending/0/callId").asText()
                        + "\",\"outcome\":\"approve\"}]}");
        assertEquals(403, refused.status(), refused.body());
    }

    @Test
    void recordsTheAuthenticatedUserAsTheApproverAndRefusesASecondDecision() {
        Orders orders = new Orders(store, 0);
        LangbraidServer server = start(orders, store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");
        String run = alice.post("/v1/runs", ORDER).json().path("id").asText();
        JsonNode paused = awaitStatus(alice, run, "awaiting_decision");
        JsonNode pending = paused.at("/pending/0");
        assertEquals("send", pending.path("tool").asText());
        assertEquals("approval_required", pending.path("reason").asText());
        assertEquals(pending, alice.get("/v1/runs/" + run + "/decisions").json()
                .at("/pending/0"));
        String decision = "{\"decisions\":[{\"callId\":\"" + pending.path("callId").asText()
                + "\",\"outcome\":\"approve\",\"decidedBy\":\"mallory\"}]}";

        Http.Response decided = alice.post("/v1/runs/" + run + "/decisions", decision);
        JsonNode done = awaitStatus(alice, run, "completed");
        Http.Response again = alice.post("/v1/runs/" + run + "/decisions", decision);

        assertEquals(202, decided.status(), decided.body());
        assertEquals(409, again.status(), again.body());
        assertEquals(1, orders.sent.get());
        assertEquals("[\"checked\",\"sent\"]", done.at("/output/value/notes").toString());
        String record = alice.get("/v1/runs/" + run + "/record").body();
        assertTrue(record.contains("\"decidedBy\":\"alice\""), record);
        assertFalse(record.contains("mallory"), record);
        assertTrue(alice.get("/v1/runs/" + run + "/timeline").body().contains("step send"));
        assertTrue(alice.get("/v1/runs/" + run + "/graph?format=mermaid").body()
                .startsWith("flowchart"));
    }

    /** As the description of the API allows. */
    @Test
    void rejectsACallWithoutAReason() {
        for (String reason : List.of("", ",\"reason\":null", ",\"reason\":\" \"")) {
            Orders orders = new Orders(store, 0);
            LangbraidServer server = start(orders, store, RunAccess.OWNER_ONLY);
            Http alice = new Http(server.uri(), "alice-token");
            String run = alice.post("/v1/runs", ORDER).json().path("id").asText();
            JsonNode paused = awaitStatus(alice, run, "awaiting_decision");

            Http.Response rejected = alice.post("/v1/runs/" + run + "/decisions",
                    "{\"decisions\":[{\"callId\":\"" + paused.at("/pending/0/callId").asText()
                            + "\",\"outcome\":\"reject\"" + reason + "}]}");

            assertEquals(202, rejected.status(), rejected.body());
            alice.events(run, null);
            assertEquals(0, orders.sent.get());
            String record = alice.get("/v1/runs/" + run + "/record").body();
            assertTrue(record.contains("\"value\":\"Rejected\""), record);
        }
    }

    /** A retry can come between the first request's claim of the key and its start of the run. */
    @Test
    void startsARunOnceIfARetryOvertakesTheFirstRequest() {
        ScriptedModel model = ScriptedModel.byTurn(ScriptedReply.hang());
        Agent<String> stuck = Agent.builder("stuck").model(model).store(store).build();
        String body = "{\"target\":\"stuck\",\"input\":\"Hello\"}";
        AtomicBoolean overtaken = new AtomicBoolean();
        List<Http> alice = new ArrayList<>();
        List<Http.Response> retries = new ArrayList<>();
        RunStore overtaking = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                store.append(run, expectedSequence, entries);
                if (run.value().startsWith("langbraid-server/key/")
                        && overtaken.compareAndSet(false, true)) {
                    retries.add(alice.getFirst().post("/v1/runs", body, "Idempotency-Key", "k"));
                }
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };
        LangbraidServer server = LangbraidServer.builder().agent(stuck).authenticator(USERS)
                .store(overtaking).bind("127.0.0.1", 0).start();
        servers.add(server);
        alice.add(new Http(server.uri(), "alice-token"));

        Http.Response first = alice.getFirst().post("/v1/runs", body, "Idempotency-Key", "k");

        assertEquals(201, first.status(), first.body());
        assertEquals(200, retries.getFirst().status(), retries.getFirst().body());
        String run = first.json().path("id").asText();
        assertEquals(run, retries.getFirst().json().path("id").asText());
        assertEquals("running", first.json().path("status").asText());
        assertEquals(202, alice.getFirst().post("/v1/runs/" + run + "/cancel", "").status());
        awaitStatus(alice.getFirst(), run, "cancelled");
        assertTrue(model.requests().size() <= 1, "launched once");
    }

    @Test
    void startsARunOnceForRequestsSentTogether() throws Exception {
        Orders orders = new Orders(store, 0);
        Http alice = new Http(
                start(orders, store, RunAccess.OWNER_ONLY).uri(), "alice-token");
        for (int round = 1; round <= 20; round++) {
            String key = "k" + round;
            List<Http.Response> answers = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                threads.add(Thread.ofVirtual().start(() -> answers.add(
                        alice.post("/v1/runs", ORDER, "Idempotency-Key", key))));
            }
            for (Thread thread : threads) {
                thread.join();
            }
            Set<String> runs = new TreeSet<>();
            answers.forEach(answer -> runs.add(answer.json().path("id").asText()));
            assertEquals(1, runs.size(), answers::toString);
            assertEquals(1, answers.stream().filter(answer -> answer.status() == 201).count());
            awaitStatus(alice, runs.iterator().next(), "awaiting_decision");
            assertEquals(round, orders.started());
        }
    }

    @Test
    void aRunWorksForItsOwnerWhoeverApprovesIt() {
        RunAccess everyone = new RunAccess() {
            @Override
            public boolean canRead(String user, RunInfo run) {
                return true;
            }

            @Override
            public boolean canDecide(String user, RunInfo run) {
                return true;
            }
        };
        LangbraidServer server = start(new Orders(store, 0), store, everyone);
        Http alice = new Http(server.uri(), "alice-token");
        Http bob = new Http(server.uri(), "bob-token");
        String run = alice.post("/v1/runs",
                ORDER.replaceFirst("\\{", "{\"user\":\"mallory\",")).json().path("id").asText();
        JsonNode paused = awaitStatus(alice, run, "awaiting_decision");

        bob.post("/v1/runs/" + run + "/decisions", "{\"decisions\":[{\"callId\":\""
                + paused.at("/pending/0/callId").asText() + "\",\"outcome\":\"approve\"}]}");
        awaitStatus(alice, run, "completed");

        Http.Response record = alice.get("/v1/runs/" + run + "/record");
        assertEquals("alice", record.json().at("/run/user").asText(), record.body());
        assertTrue(record.body().contains("\"decidedBy\":\"bob\""), record.body());
        assertFalse(record.body().contains("mallory"), record.body());
    }

    @Test
    void aReconnectingClientGetsTheRestWithCompletedTextOnce() {
        LangbraidServer server = start(new Orders(store, 300), store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");
        String run = alice.post("/v1/runs", ORDER).json().path("id").asText();

        List<Http.Event> before = alice.events(run, null,
                event -> event.type().equals("step_started")
                        && event.data().path("node").asText().equals("check"));
        String last = before.getLast().id();
        List<Http.Event> after = alice.events(run, last);
        List<Http.Event> replay = alice.events(run, null);

        assertEquals("end", after.getLast().type());
        assertEquals("awaiting_decision", after.getLast().data().path("status").asText());
        List<String> ids = new ArrayList<>();
        before.forEach(event -> ids.add(event.id()));
        after.forEach(event -> ids.add(event.id()));
        ids.removeLast();
        assertEquals(ids.size(), new TreeSet<>(ids).size(), "no event twice: " + ids);
        assertEquals(List.of("Two pots of tea"), texts(replay),
                "a late client gets the whole text once, and no deltas");
        assertTrue(replay.stream().noneMatch(event -> event.type().equals("text_delta")));
    }

    @Test
    void aNewServerOnTheSameStoreCarriesOn() {
        Orders orders = new Orders(store, 0);
        LangbraidServer first = start(orders, store, RunAccess.OWNER_ONLY);
        Http alice = new Http(first.uri(), "alice-token");
        String run = alice.post("/v1/runs", ORDER, "Idempotency-Key", "k1").json()
                .path("id").asText();
        JsonNode paused = awaitStatus(alice, run, "awaiting_decision");
        List<Http.Event> seen = alice.events(run, null);
        first.close();

        LangbraidServer second = start(orders, store, RunAccess.OWNER_ONLY);
        alice = new Http(second.uri(), "alice-token");
        Http.Response retried = alice.post("/v1/runs", ORDER, "Idempotency-Key", "k1");
        assertEquals(200, retried.status(), retried.body());
        assertEquals(run, retried.json().path("id").asText());
        assertEquals(paused, alice.get("/v1/runs/" + run).json());
        assertEquals(seen, alice.events(run, null), "the same events, with the same IDs");
        assertEquals(404, new Http(second.uri(), "bob-token").get("/v1/runs/" + run).status());

        alice.post("/v1/runs/" + run + "/decisions", "{\"decisions\":[{\"callId\":\""
                + paused.at("/pending/0/callId").asText() + "\",\"outcome\":\"approve\"}]}");
        awaitStatus(alice, run, "completed");
        List<Http.Event> rest = alice.events(run, seen.get(seen.size() - 2).id());
        assertEquals("run_started", rest.getFirst().type());
        assertTrue(rest.getFirst().data().path("resumed").asBoolean());
        assertEquals(1, orders.started());
        assertEquals(1, orders.sent.get());
    }

    @Test
    void resumesARunThatStoppedWithTheServer() {
        DyingStore dying = new DyingStore();
        Orders orders = new Orders(dying, 0);
        LangbraidServer server = start(orders, store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");
        dying.dieAfter("step_finished");
        String run = alice.post("/v1/runs", ORDER).json().path("id").asText();
        JsonNode interrupted = awaitStatus(alice, run, "interrupted");
        assertEquals(409, alice.post("/v1/runs/" + run + "/decisions",
                "{\"decisions\":[{\"callId\":\"x\",\"outcome\":\"approve\"}]}").status());

        dying.revive();
        Http.Response resumed = alice.post("/v1/runs/" + run + "/resume", "");

        assertEquals(202, resumed.status(), resumed.body());
        assertEquals(run, interrupted.path("id").asText());
        awaitStatus(alice, run, "awaiting_decision");
        assertEquals(409, alice.post("/v1/runs/" + run + "/resume", "").status());
        assertEquals(1, orders.started(), "the draft was journaled, so it isn't asked again");
    }

    @Test
    void cancelsARunningRun() {
        Agent<String> stuck = Agent.builder("stuck")
                .model(ScriptedModel.of(ScriptedReply.hang())).store(store).build();
        LangbraidServer server = LangbraidServer.builder().agent(stuck).authenticator(USERS)
                .store(store).bind("127.0.0.1", 0).start();
        servers.add(server);
        Http alice = new Http(server.uri(), "alice-token");
        String run = alice.post("/v1/runs", "{\"target\":\"stuck\",\"input\":\"Hello\"}")
                .json().path("id").asText();
        assertEquals("running", alice.get("/v1/runs/" + run).json().path("status").asText());

        assertEquals(404, new Http(server.uri(), "bob-token")
                .post("/v1/runs/" + run + "/cancel", "").status());
        assertEquals(202, alice.post("/v1/runs/" + run + "/cancel", "").status());

        awaitStatus(alice, run, "cancelled");
        assertEquals(409, alice.post("/v1/runs/" + run + "/cancel", "").status());
    }

    @Test
    void refusesInputThatDoesNotFit() {
        LangbraidServer server = start(new Orders(store, 0), store, RunAccess.OWNER_ONLY);
        Http alice = new Http(server.uri(), "alice-token");

        assertEquals(400, alice.post("/v1/runs", "{\"target\":\"orders\",\"input\":\"tea\"}")
                .status());
        assertEquals(400, alice.post("/v1/runs", "{\"target\":\"nothing\",\"input\":{}}")
                .status());
        assertEquals(400, alice.post("/v1/runs", "not json").status());
        assertEquals(413, alice.post("/v1/runs", "{\"x\":\"" + "a".repeat(1 << 20) + "\"}")
                .status());
        assertEquals("[{\"name\":\"orders\",\"kind\":\"graph\"}]",
                alice.get("/v1/targets").body());
    }

    @Test
    void refusesPostsThatAreNotJson() throws Exception {
        LangbraidServer server = start(new Orders(store, 0), store, RunAccess.OWNER_ONLY);

        // What a web page can send to any site without asking it first.
        java.net.http.HttpResponse<String> form = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(server.uri().resolve("/v1/runs"))
                        .header("Authorization", "Bearer alice-token")
                        .header("Content-Type", "text/plain")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(ORDER)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());

        assertEquals(415, form.statusCode());
    }

    @Test
    void withoutAnAuthenticatorOnlyServesRequestsThatNameTheLocalMachine() throws Exception {
        Orders orders = new Orders(store, 0);
        LangbraidServer server = LangbraidServer.builder().graph(orders.graph)
                .bind("127.0.0.1", 0).start();
        servers.add(server);

        assertEquals(200, rawGet(server, "127.0.0.1:" + server.uri().getPort()));
        assertEquals(200, rawGet(server, "localhost"));
        assertEquals(401, rawGet(server, "attacker.example:" + server.uri().getPort()),
                "a page whose name resolves to 127.0.0.1");
    }

    @Test
    void refusesToRunMoreThanItMay() {
        Agent<String> stuck = Agent.builder("stuck")
                .model(ScriptedModel.byTurn(ScriptedReply.hang())).store(store).build();
        LangbraidServer server = LangbraidServer.builder().agent(stuck).authenticator(USERS)
                .maxRunningRuns(1).bind("127.0.0.1", 0).start();
        servers.add(server);
        Http alice = new Http(server.uri(), "alice-token");
        String body = "{\"target\":\"stuck\",\"input\":\"Hello\"}";
        String first = alice.post("/v1/runs", body).json().path("id").asText();

        Http.Response second = alice.post("/v1/runs", body);

        assertEquals(429, second.status(), second.body());
        alice.post("/v1/runs/" + first + "/cancel", "");
        awaitStatus(alice, first, "cancelled");
        assertEquals(201, alice.post("/v1/runs", body).status());
    }

    /** Sends a GET with this Host header, which java.net.http doesn't allow setting. */
    private static int rawGet(LangbraidServer server, String host) throws Exception {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.uri().getPort())) {
            socket.getOutputStream().write(("GET /v1/targets HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(
                    socket.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test
    void theOpenApiDescriptionCoversEveryRoute() throws Exception {
        LangbraidServer server = start(new Orders(store, 0), store, RunAccess.OWNER_ONLY);
        JsonNode api = new Http(server.uri(), null).get("/v1/openapi.json").json();

        Set<String> routes = new TreeSet<>();
        api.path("paths").properties().forEach(path -> path.getValue().properties()
                .forEach(entry -> {
                    String method = entry.getKey();
                    if (!method.equals("parameters")) {
                        routes.add(method.toUpperCase() + " " + path.getKey());
                    }
                }));

        assertEquals("3.1.0", api.path("openapi").asText());
        assertEquals(new TreeSet<>(List.of(
                "GET /v1/openapi.json",
                "GET /v1/targets",
                "POST /v1/runs",
                "GET /v1/runs/{runId}",
                "GET /v1/runs/{runId}/events",
                "GET /v1/runs/{runId}/decisions",
                "POST /v1/runs/{runId}/decisions",
                "POST /v1/runs/{runId}/resume",
                "POST /v1/runs/{runId}/cancel",
                "GET /v1/runs/{runId}/record",
                "GET /v1/runs/{runId}/timeline",
                "GET /v1/runs/{runId}/graph",
                "GET /v1/conversations/{conversationId}",
                "DELETE /v1/conversations/{conversationId}")), routes);
    }

    private LangbraidServer start(Orders orders, RunStore serverStore, RunAccess access) {
        LangbraidServer server = LangbraidServer.builder()
                .graph(orders.graph)
                .authenticator(USERS)
                .access(access)
                .store(serverStore)
                .bind("127.0.0.1", 0)
                .start();
        servers.add(server);
        return server;
    }

    static JsonNode awaitStatus(Http user, String run, String status) {
        long until = System.currentTimeMillis() + 10_000;
        JsonNode json = null;
        while (System.currentTimeMillis() < until) {
            json = user.get("/v1/runs/" + run).json();
            if (json.path("status").asText().equals(status)) {
                return json;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Run " + run + " is not " + status + ": " + json);
    }

    private static List<String> texts(List<Http.Event> events) {
        List<String> texts = new ArrayList<>();
        events.stream().filter(event -> event.type().equals("text"))
                .forEach(event -> texts.add(event.data().path("text").asText()));
        return texts;
    }

    /** A store that refuses to write after a given entry, as if the process had died. */
    static final class DyingStore implements RunStore {

        private final InMemoryRunStore inner = new InMemoryRunStore();
        private final AtomicBoolean dead = new AtomicBoolean();
        private volatile String after;

        void dieAfter(String type) {
            after = type;
        }

        void revive() {
            after = null;
            dead.set(false);
        }

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries)
                throws ConflictException {
            if (dead.get()) {
                throw new IllegalStateException("The process died");
            }
            inner.append(run, expectedSequence, entries);
            if (after != null && entries.stream().anyMatch(e -> e.type().equals(after))) {
                dead.set(true);
            }
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public boolean exists(RunId run) {
            return inner.exists(run);
        }

        @Override
        public List<JournalEntry> readFromLast(RunId run, String type) {
            return inner.readFromLast(run, type);
        }

        @Override
        public void delete(RunId run) {
            if (dead.get()) {
                throw new IllegalStateException("The process died");
            }
            inner.delete(run);
        }
    }
}
