// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.server.LangbraidServerTest.awaitStatus;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.content.ContentRef;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.content.InMemoryContentStore;
import uk.appsthatmatter.langbraid.core.context.ContextPolicy;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEnd;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.retention.KeptReason;
import uk.appsthatmatter.langbraid.core.retention.RetentionReport;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** Deletes a server's runs, and checks that nothing of them is left and nothing runs again. */
@Timeout(60)
class ServerRetentionTest {

    record Item(String id) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "the-secret";
    private static final String BODY = "{\"target\":\"agent\",\"input\":\"" + SECRET + "\"}";
    private static final String CHAT = "{\"target\":\"agent\",\"input\":\"" + SECRET
            + "\",\"conversation\":\"chat-1\"}";

    private final List<LangbraidServer> servers = new ArrayList<>();
    private final AtomicInteger sent = new AtomicInteger();

    @AfterEach
    void stop() {
        servers.forEach(LangbraidServer::close);
    }

    @Test
    void deletesOneRunAndItsInputAndNeverRunsItAgain() {
        Stores stores = new Stores();
        LangbraidServer server = start(stores);
        Http alice = http(server);
        String run = finish(alice, alice.post("/v1/runs", BODY, "Idempotency-Key", "k"));
        String other = finish(alice, alice.post("/v1/runs", BODY));
        assertTrue(stores.holds(SECRET));

        assertEquals(new RetentionReport(2, 0, Map.of()),
                server.retention().dryRun().deleteRun(new RunId(run)));
        assertEquals(200, alice.get("/v1/runs/" + run).status());
        assertEquals(new RetentionReport(2, 0, Map.of()),
                server.retention().deleteRun(new RunId(run)), "with the run it started");
        server.retention().deleteRun(new RunId(other));

        assertFalse(stores.holds(SECRET));
        assertEquals(1, stores.journals().size(), "only the key");
        for (Http http : List.of(alice, http(start(stores)))) {
            assertEquals(404, http.get("/v1/runs/" + run).status());
            assertEquals(404, http.post("/v1/runs/" + run + "/resume", "").status());
            Http.Response retried = http.post("/v1/runs", BODY, "Idempotency-Key", "k");
            assertEquals(410, retried.status(), retried.body());
            assertEquals("run_deleted", retried.json().path("error").asText());
            assertEquals(422, http.post("/v1/runs", BODY.replace(SECRET, "else"),
                    "Idempotency-Key", "k").status());
        }
        assertEquals(2, sent.get());
        assertEquals(Map.of(KeptReason.UNKNOWN, 1L),
                server.retention().deleteRun(new RunId(run)).kept());
    }

    @Test
    void deletesAConversationAndItsContentForAClientAndForTheApplication() {
        for (boolean client : List.of(true, false)) {
            Stores stores = new Stores();
            LangbraidServer server = start(stores);
            Http alice = http(server);
            String first = finish(alice, alice.post("/v1/runs", CHAT, "Idempotency-Key", "k"));
            finish(alice, alice.post("/v1/runs", CHAT));
            assertEquals(Map.of(KeptReason.IN_CONVERSATION, 1L),
                    server.retention().deleteRun(new RunId(first)).kept());

            if (client) {
                assertEquals(204, alice.delete("/v1/conversations/chat-1").status());
            } else {
                assertEquals(new RetentionReport(4, 1, Map.of()), server.retention()
                        .deleteConversation(new Caller("alice").conversation("chat-1")));
            }

            assertFalse(stores.holds(SECRET));
            assertEquals(0, stores.contents.size());
            assertEquals(1, stores.journals().size());
            assertEquals(404, alice.get("/v1/conversations/chat-1").status());
            assertEquals(410, alice.post("/v1/runs", CHAT, "Idempotency-Key", "k").status());
        }
    }

    @Test
    void forgetsKeysOnlyAfterTheirTime() throws Exception {
        Stores stores = new Stores();
        LangbraidServer server = start(stores);
        Http alice = http(server);
        finish(alice, alice.post("/v1/runs", BODY, "Idempotency-Key", "k"));

        assertEquals(2, server.retention().deleteFinishedBefore(afterNow()).runs());
        server.retention().deleteFinishedBefore(afterNow());
        assertEquals(410, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());

        server.retention().dryRun().withDeletedKeysKeptFor(Duration.ZERO)
                .deleteFinishedBefore(afterNow());
        assertEquals(1, stores.journals().size());
        server.retention().withDeletedKeysKeptFor(Duration.ZERO).deleteFinishedBefore(afterNow());
        assertEquals(Set.of(), stores.journals());
        assertEquals(201, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());
    }

    @Test
    void keepsRunsThatHaveNotFinished() throws Exception {
        Stores stores = new Stores();
        Agent<String> agent = Agent.builder("agent").store(stores)
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "send", "{\"id\":\"1\"}")), text("Done")))
                .tools(send()).requireApproval("send").build();
        LangbraidServer server = start(stores, agent);
        Http alice = http(server);
        String run = id(alice.post("/v1/runs", BODY, "Idempotency-Key", "k"));
        String call = awaitStatus(alice, run, "awaiting_decision")
                .at("/pending/0/callId").asText();

        assertEquals(RetentionReport.NONE, server.retention().deleteFinishedBefore(afterNow()));
        assertEquals(Map.of(KeptReason.NOT_FINISHED, 1L),
                server.retention().deleteRun(new RunId(run)).kept());

        assertEquals(200, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());
        alice.post("/v1/runs/" + run + "/decisions", "{\"decisions\":[{\"callId\":\"" + call
                + "\",\"outcome\":\"approve\"}]}");
        awaitStatus(alice, run, "completed");
        assertEquals(1, sent.get());
    }

    /** The key's entry held the input, and the run's didn't say which key started it. */
    @Test
    void deletesWhatAnEarlierVersionKept() throws Exception {
        for (boolean byAge : List.of(true, false)) {
            Stores stores = new Stores();
            Http before = http(start(stores));
            String run = finish(before, before.post("/v1/runs", BODY, "Idempotency-Key", "k"));
            String kept = finish(before, before.post("/v1/runs",
                    BODY.replace(SECRET, "kept"), "Idempotency-Key", "k2"));
            stores.rewriteAsBefore012();
            LangbraidServer server = start(stores);
            Http alice = http(server);
            assertEquals(run, id(alice.post("/v1/runs", BODY, "Idempotency-Key", "k")));

            if (byAge) {
                server.retention().deleteFinishedBefore(afterNow());
            } else {
                server.retention().deleteRun(new RunId(run));
                assertEquals(kept, id(alice.post("/v1/runs",
                        BODY.replace(SECRET, "kept"), "Idempotency-Key", "k2")));
                server.retention().deleteRun(new RunId(kept));
            }

            assertFalse(stores.holds(SECRET));
            int ran = sent.get();
            assertEquals(410, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());
            assertEquals(ran, sent.get());
        }
    }

    /** The server's store can't list, so the key's entry stays. It must still not start the run. */
    @Test
    void aKeyOfAnEarlierVersionNeverRunsADeletedRunAgain() {
        Stores stores = new Stores();
        Http before = http(start(stores));
        String run = finish(before, before.post("/v1/runs", BODY, "Idempotency-Key", "k"));
        stores.rewriteAsBefore012();
        stores.canList = false;
        LangbraidServer server = start(stores);

        assertThrows(UnsupportedOperationException.class,
                () -> server.retention().deleteFinishedBefore(Instant.now()));
        assertEquals(2, server.retention().deleteRun(new RunId(run)).runs());

        assertEquals(410, http(server).post("/v1/runs", BODY, "Idempotency-Key", "k").status());
        assertEquals(1, sent.get());
    }

    /** The application deleted the run itself, without the server's input and events. */
    @Test
    void cleansUpAfterARunThatTheApplicationDeleted() {
        Stores stores = new Stores();
        LangbraidServer server = start(stores);
        Http alice = http(server);
        String run = finish(alice, alice.post("/v1/runs", CHAT.replace(
                ",\"conversation\":\"chat-1\"", ""), "Idempotency-Key", "k"));
        stores.inner.delete(new RunId(run));

        assertEquals(1, server.retention().deleteRun(new RunId(run)).runs());

        assertEquals(410, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());
        assertFalse(stores.journals().stream().anyMatch(id -> id.value().endsWith(run)));
    }

    /** Another server process on the same store remembers the run and its input. */
    @Test
    void anotherServerNoticesThatARunWasDeleted() {
        Stores stores = new Stores();
        LangbraidServer server = start(stores);
        Http other = http(start(stores));
        String run = finish(other, other.post("/v1/runs", BODY, "Idempotency-Key", "k"));

        server.retention().deleteRun(new RunId(run));

        assertEquals(404, other.get("/v1/runs/" + run).status());
        assertEquals(404, other.post("/v1/runs/" + run + "/resume", "").status());
    }

    /** The run is deleted after a retry found it, and before the retry writes. */
    @Test
    void aRetryDoesNotBringADeletedRunBack() {
        Stores stores = new Stores();
        LangbraidServer server = start(stores);
        Http alice = http(start(stores));
        String run = finish(alice, alice.post("/v1/runs", BODY, "Idempotency-Key", "k"));
        stores.beforeAccepting = () -> server.retention().deleteRun(new RunId(run));

        assertEquals(410, alice.post("/v1/runs", BODY, "Idempotency-Key", "k").status());

        assertFalse(stores.holds(SECRET));
        assertEquals(1, stores.journals().size(), "only the key");
        assertEquals(1, sent.get());
    }

    @Test
    void aRefusedTurnCanStillStartWithItsKey() throws Exception {
        Stores stores = new Stores();
        Agent<String> agent = Agent.builder("agent").store(stores)
                .model(ScriptedModel.byTurn(text("One"), text("Two"))).build();
        LangbraidServer server = start(stores, agent);
        Http alice = http(server);
        String first = finish(alice, alice.post("/v1/runs", CHAT));
        List<JournalEntry> journal = stores.read(new RunId(first));
        stores.inner.delete(new RunId(first));
        assertEquals(409, alice.post("/v1/runs", CHAT, "Idempotency-Key", "k").status());
        stores.inner.append(new RunId(first), 0, journal);

        server.retention().deleteFinishedBefore(journal.getFirst().at());
        server.retention().deleteFinishedBefore(Instant.EPOCH.plusSeconds(1));
        stores.age("server_idempotency_key", Duration.ofDays(2));
        server.retention().deleteFinishedBefore(Instant.now().minus(Duration.ofDays(1)));
        finish(alice, alice.post("/v1/runs", CHAT, "Idempotency-Key", "k"));
        assertEquals(2, alice.get("/v1/conversations/chat-1").json().path("turns").size());
    }

    /** The agent that saved it isn't served any more. */
    @Test
    void deletesContentOfStoresThatTheServerIsTold() {
        for (boolean client : List.of(true, false)) {
            Stores stores = new Stores();
            Http before = http(start(stores));
            finish(before, before.post("/v1/runs", CHAT));
            Agent<String> successor = Agent.builder("successor").store(stores)
                    .model(ScriptedModel.of()).build();
            LangbraidServer server = LangbraidServer.builder().agent(successor).store(stores)
                    .contentStore(stores.content()).bind("127.0.0.1", 0)
                    .authenticator(Authenticator.bearer(token -> token)).start();
            servers.add(server);
            if (client) {
                assertEquals(204, http(server).delete("/v1/conversations/chat-1").status());
            } else {
                LangbraidServer untold = start(stores, successor);
                assertEquals(Map.of(KeptReason.HAS_CONTENT, 1L), untold.retention()
                        .deleteFinishedBefore(Instant.now().plusSeconds(1)).kept());
                untold.retention().withContent(stores.content())
                        .deleteFinishedBefore(Instant.now().plusSeconds(1));
            }
            assertEquals(0, stores.contents.size());
            assertFalse(stores.holds(SECRET));
        }
    }

    @Test
    void repeatsADeletionThatStoppedAtAnyWrite() throws Exception {
        for (int stopAt = 0; ; stopAt++) {
            Stores stores = new Stores();
            sent.set(0);
            LangbraidServer server = start(stores);
            Http alice = http(server);
            String run = finish(alice, alice.post("/v1/runs", BODY, "Idempotency-Key", "k"));
            finish(alice, alice.post("/v1/runs", CHAT, "Idempotency-Key", "chat"));
            Instant before = afterNow();
            stores.left = stopAt;
            boolean stopped = false;
            try {
                server.retention().deleteFinishedBefore(before);
            } catch (IllegalStateException e) {
                stopped = true;
            }
            stores.left = Integer.MAX_VALUE;

            String at = "stopped at write " + stopAt;
            LangbraidServer restarted = start(stores);
            Http after = http(restarted);
            for (String[] each : List.of(new String[] {BODY, "k"}, new String[] {CHAT, "chat"})) {
                int status = after.post("/v1/runs", each[0], "Idempotency-Key", each[1]).status();
                assertTrue(Set.of(200, 410).contains(status), at + ": " + status);
            }
            after.post("/v1/runs/" + run + "/resume", "");
            restarted.retention().deleteFinishedBefore(before);
            assertFalse(stores.holds(SECRET), at);
            assertEquals(0, stores.contents.size(), at);
            assertEquals(2, stores.journals().size(), at + ": only the keys");
            assertEquals(410,
                    after.post("/v1/runs", BODY, "Idempotency-Key", "k").status(), at);
            assertEquals(2, sent.get(), at);
            if (!stopped) {
                assertTrue(stopAt > 15, at);
                break;
            }
        }
    }

    /** A helper saves a large result, and the agent then sends something. */
    private LangbraidServer start(Stores stores) {
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "large", "{\"id\":\"1\"}")), text("Helped")))
                .tools(Tools.of("large", "Returns much", Item.class, ToolEffect.READ_ONLY,
                        (item, context) -> SECRET.repeat(1000)))
                .contentStore(stores.content())
                .contextPolicy(ContextPolicy.defaults().withResultSize(2048, 512)).build();
        var work = toolCalls(toolCall("1", "helper", "{\"input\":\"" + SECRET + "\"}"),
                toolCall("2", "send", "{\"id\":\"1\"}"));
        return start(stores, Agent.builder("agent").store(stores)
                .model(ScriptedModel.byTurn(work, text("Done"), work, text("Done")))
                .tools(helper.asTool("Helps"), send()).build());
    }

    private LangbraidServer start(RunStore store, Agent<String> agent) {
        LangbraidServer server = LangbraidServer.builder().agent(agent).store(store)
                .authenticator(Authenticator.bearer(token -> token)).bind("127.0.0.1", 0).start();
        servers.add(server);
        return server;
    }

    private uk.appsthatmatter.langbraid.core.tool.Tool send() {
        return Tools.of("send", "Sends", Item.class, ToolEffect.SIDE_EFFECT, (item, context) -> {
            sent.incrementAndGet();
            return "sent";
        });
    }

    private static Http http(LangbraidServer server) {
        return new Http(server.uri(), "alice");
    }

    private static String id(Http.Response started) {
        assertTrue(started.status() < 300, started.body());
        return started.json().path("id").asText();
    }

    /** Waits for the end, and for the last event, which the server keeps just after it. */
    private static String finish(Http user, Http.Response started) {
        String run = id(started);
        awaitStatus(user, run, "completed");
        return run;
    }

    private static Instant afterNow() throws InterruptedException {
        Thread.sleep(2);
        return Instant.now();
    }

    /** One run store and one content store that can be searched, and can stop at a write. */
    private static final class Stores implements RunStore {

        private final InMemoryRunStore inner = new InMemoryRunStore();
        private final InMemoryContentStore innerContents = new InMemoryContentStore();
        private final Set<RunId> written = ConcurrentHashMap.newKeySet();
        private final Map<ContentRef, RunId> contents = new ConcurrentHashMap<>();
        private volatile Runnable beforeAccepting;
        private volatile boolean canList = true;
        private volatile int left = Integer.MAX_VALUE;

        @Override
        public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
            Runnable first = beforeAccepting;
            if (first != null && entries.getFirst().type().equals("server_run_accepted")) {
                beforeAccepting = null;
                first.run();
            }
            count();
            written.add(run);
            inner.append(run, expectedSequence, entries);
        }

        void rewriteAsBefore012() {
            for (RunId run : journals()) {
                List<JournalEntry> entries = inner.read(run).stream().map(this::old).toList();
                inner.delete(run);
                inner.append(run, 0, entries);
            }
        }

        void age(String type, Duration by) {
            for (RunId run : journals()) {
                List<JournalEntry> entries = inner.read(run);
                if (entries.getFirst().type().equals(type)) {
                    inner.delete(run);
                    inner.append(run, 0, entries.stream().map(entry -> new JournalEntry(
                            entry.sequence(), entry.at().minus(by), entry.formatVersion(),
                            entry.type(), entry.dataJson())).toList());
                }
            }
        }

        /** As 0.1.1 wrote it: a key's entry has the input, and a run's entry has no key. */
        private JournalEntry old(JournalEntry entry) {
            try {
                ObjectNode data = (ObjectNode) JSON.readTree(entry.dataJson());
                switch (entry.type()) {
                    case "server_idempotency_key" -> data.put("input",
                            "\"" + SECRET + "\"");
                    case "server_run_accepted" -> data.remove("key");
                    default -> { }
                }
                return new JournalEntry(entry.sequence(), entry.at(), entry.formatVersion(),
                        entry.type(), data.toString());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public void delete(RunId run) {
            count();
            inner.delete(run);
        }

        @Override
        public List<JournalEnd> listByLastEntry(
                String type, Instant before, JournalEnd after, int limit) {
            return canList ? inner.listByLastEntry(type, before, after, limit)
                    : RunStore.super.listByLastEntry(type, before, after, limit);
        }

        private synchronized void count() {
            if (left-- <= 0) {
                left = 0;
                throw new IllegalStateException("The process died");
            }
        }

        ContentStore content() {
            return new ContentStore() {
                @Override
                public void saveBytes(RunId run, ContentRef ref, byte[] utf8) {
                    contents.put(ref, run);
                    innerContents.saveBytes(run, ref, utf8);
                }

                @Override
                public Optional<StoredBytes> readBytes(
                        RunId run, ContentRef ref, long offset, int length) {
                    return innerContents.readBytes(run, ref, offset, length);
                }

                @Override
                public void delete(RunId run) {
                    count();
                    contents.values().removeIf(run::equals);
                    innerContents.delete(run);
                }
            };
        }

        Set<RunId> journals() {
            return written.stream().filter(inner::exists)
                    .collect(java.util.stream.Collectors.toSet());
        }

        boolean holds(String text) {
            return !contents.isEmpty() || journals().stream()
                    .anyMatch(run -> inner.read(run).toString().contains(text));
        }
    }
}
