// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.server.LangbraidServerTest.awaitStatus;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.conversation.Conversations;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.JournalEntry;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Caller;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.test.ScriptedModel;
import uk.appsthatmatter.langbraid.test.ScriptedReply;

/** Conversations over HTTP, and the tenants that runs and conversations belong to. */
@Timeout(60)
class ConversationsTest {

    record Item(String id) {}

    /** "alice" is a user of two tenants, and one without any. */
    private static final Map<String, Caller> CALLERS = Map.of(
            "alice", new Caller("alice"),
            "bob", new Caller("bob"),
            "acme-alice", new Caller("alice", "acme"),
            "other-alice", new Caller("alice", "other"));
    private static final String CHAT = "/v1/conversations/chat-1";

    private final InMemoryRunStore store = new InMemoryRunStore();
    private final List<LangbraidServer> servers = new ArrayList<>();
    private final AtomicInteger saved = new AtomicInteger();
    private final Set<String> tenants = ConcurrentHashMap.newKeySet();

    @AfterEach
    void stop() {
        servers.forEach(LangbraidServer::close);
    }

    @Test
    void holdsAConversation() {
        ScriptedModel model = ScriptedModel.of(text("One"), text("Two"));
        Http alice = http(start(agent(store, model), store), "alice");

        String first = finish(alice, say(alice, "a", "chat-1"));
        String second = finish(alice, say(alice, "b", "chat-1"));

        assertEquals(3, model.requests().getLast().messages().size());
        JsonNode chat = alice.get(CHAT).json();
        assertEquals("chat-1", chat.path("id").asText());
        assertEquals(List.of(first, second),
                List.of(chat.at("/turns/0/id").asText(), chat.at("/turns/1/id").asText()));
        assertEquals(2, chat.path("turns").size());
        assertEquals("a", chat.at("/turns/0/input/value").asText(), chat.toString());
        assertEquals("One", chat.at("/turns/0/output/value").asText());
        assertEquals("completed", chat.at("/turns/0/status").asText());
        assertEquals("chat-1", chat.at("/turns/0/conversation").asText());
        assertTrue(chat.at("/turns/0/at").isTextual());
        assertEquals("chat-1",
                alice.get("/v1/runs/" + first).json().path("conversation").asText());
    }

    @Test
    void oneCallerCannotReachOrNoticeAnothersConversation() {
        ScriptedModel model = ScriptedModel.byTurn(text("One"), text("Two"));
        Agent<String> agent = agent(store, model);
        LangbraidServer server = start(agent, store);
        Http owner = http(server, "acme-alice");
        String secret = finish(owner, say(owner, "secret", "chat-1"));
        String before = owner.get(CHAT).body();

        for (String other : List.of("alice", "bob", "other-alice")) {
            Http http = http(server, other);
            for (String id : List.of("chat-1", "never-used")) {
                Http.Response read = http.get("/v1/conversations/" + id);
                assertEquals(404, read.status());
                assertEquals("{\"error\":\"not_found\",\"message\":\"Not found\"}", read.body());
                assertEquals(read, http.delete("/v1/conversations/" + id));
                Http.Response said = say(http, "hello", id);
                assertEquals(201, said.status(), "as for an ID that nobody uses");
                finish(http, said);
                assertEquals(List.of(Message.user("hello")),
                        model.requests().getLast().messages(), "nothing of the other's");
                assertEquals(1, http.get("/v1/conversations/" + id).json().path("turns").size());
            }
            assertEquals(404, http.get("/v1/runs/" + secret).status());
            assertEquals(204, http.delete(CHAT).status(), "only their own");
        }
        assertEquals(before, owner.get(CHAT).body());
    }

    @Test
    void tenantsReachToolsAndKeepRunsApart() {
        RunAccess generous = new RunAccess() {
            @Override
            public boolean canRead(String user, RunInfo run) {
                return true;
            }
        };
        LangbraidServer server = start(saver(store), store, generous);
        Http acme = http(server, "acme-alice");
        String body = "{\"target\":\"agent\",\"input\":\"go\",\"tenant\":\"mallory\"}";
        Http.Response started = acme.post("/v1/runs", body, "Idempotency-Key", "k");
        String run = started.json().path("id").asText();
        approve(acme, run);

        assertEquals(Set.of("acme"), tenants);
        assertEquals("acme",
                acme.get("/v1/runs/" + run + "/record").json().at("/run/tenant").asText());
        for (String other : List.of("other-alice", "alice", "bob")) {
            assertEquals(404, http(server, other).get("/v1/runs/" + run).status(), other);
            Http.Response same = http(server, other).post("/v1/runs", body, "Idempotency-Key", "k");
            assertEquals(201, same.status(), "keys are apart too");
            assertNotEquals(run, same.json().path("id").asText());
        }
        String bobs = http(server, "bob").post("/v1/runs", body).json().path("id").asText();
        assertEquals(200, http(server, "alice").get("/v1/runs/" + bobs).status(),
                "the application's rule still holds within a tenant");
    }

    @Test
    void tellsTheOwnerWhichTurnHoldsTheConversationUp() {
        LangbraidServer server = start(saver(store), store);
        Http alice = http(server, "alice");
        String paused = id(say(alice, "a", "chat-1"));
        awaitStatus(alice, paused, "awaiting_decision");

        for (Http.Response busy : List.of(
                say(alice, "b", "chat-1", "Idempotency-Key", "k"), alice.delete(CHAT))) {
            assertEquals(409, busy.status(), busy.body());
            assertEquals("conversation_busy", busy.json().path("error").asText());
            assertEquals(paused, busy.json().path("runId").asText());
            assertEquals("awaiting_decision", busy.json().path("status").asText());
            assertTrue(busy.json().path("paused").asBoolean());
            assertFalse(busy.body().contains("langbraid-server/"), busy.body());
        }
        assertEquals(1, alice.get(CHAT).json().path("turns").size());

        approve(alice, paused);
        finish(alice, say(alice, "b", "chat-1", "Idempotency-Key", "k"));
        assertEquals(2, alice.get(CHAT).json().path("turns").size());
    }

    @Test
    void aTurnThatRunsHoldsTheConversationUpUntilItIsCancelled() {
        Http alice = http(start(agent(store, ScriptedModel.of(
                ScriptedReply.hang(), text("Two"))), store), "alice");
        String running = id(say(alice, "a", "chat-1"));

        Http.Response busy = say(alice, "b", "chat-1");

        assertEquals(409, busy.status());
        assertEquals("running", busy.json().path("status").asText());
        assertFalse(busy.json().path("paused").asBoolean());
        assertEquals(409, alice.delete(CHAT).status());
        alice.post("/v1/runs/" + running + "/cancel", "");
        awaitStatus(alice, running, "cancelled");
        finish(alice, say(alice, "b", "chat-1"));
    }

    @Test
    void cancellingAPausedTurnFreesItsConversation() {
        Http alice = http(start(saver(store), store), "alice");
        String paused = id(say(alice, "a", "chat-1"));
        awaitStatus(alice, paused, "awaiting_decision");

        assertEquals(202, alice.post("/v1/runs/" + paused + "/cancel", "").status());

        awaitStatus(alice, paused, "cancelled");
        assertEquals(0, saved.get());
        assertEquals(204, alice.delete(CHAT).status());
        String alone = id(alice.post("/v1/runs", "{\"target\":\"agent\",\"input\":\"a\"}"));
        awaitStatus(alice, alone, "awaiting_decision");
        assertEquals(409, alice.post("/v1/runs/" + alone + "/cancel", "").status(),
                "as before, outside a conversation");
    }

    @Test
    void refusesConversationsThatCannotBe() {
        Orders orders = new Orders(store, 0);
        LangbraidServer server = LangbraidServer.builder().graph(orders.graph)
                .agent(agent(store, ScriptedModel.of())).authenticator(users()).store(store)
                .bind("127.0.0.1", 0).start();
        servers.add(server);
        Http alice = http(server, "alice");

        Http.Response graph = alice.post("/v1/runs", "{\"target\":\"orders\",\"input\":"
                + "{\"item\":\"tea\",\"draft\":\"\",\"notes\":[]},\"conversation\":\"chat-1\"}");
        assertEquals(400, graph.status());
        assertTrue(graph.body().contains("only agents can"), graph.body());
        for (String id : List.of("\"\"", "7", "\"a/b\"", "\"..\"", "\"a b\"",
                "\"" + "a".repeat(129) + "\"")) {
            assertEquals(400, alice.post("/v1/runs", "{\"target\":\"agent\",\"input\":\"a\","
                    + "\"conversation\":" + id + "}").status(), id);
        }
        assertEquals(404, alice.get("/v1/conversations/a%20b").status());
        assertEquals(405, alice.post(CHAT, "").status());
        assertEquals(0, orders.started());
    }

    @Test
    void deletesAConversationAndEverythingAboutItsRuns() {
        Counting counting = new Counting(store, Integer.MAX_VALUE);
        Agent<String> helper = Agent.builder("helper")
                .model(ScriptedModel.byTurn(text("Helped"))).build();
        Agent<String> agent = Agent.builder("agent").model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "helper", "{\"input\":\"x\"}")), text("private")))
                .tools(helper.asTool("Helps")).store(counting).build();
        Http alice = http(start(agent, counting), "alice");
        String run = finish(alice, say(alice, "private", "chat-1", "Idempotency-Key", "k"));

        assertEquals(204, alice.delete(CHAT).status());

        assertEquals(404, alice.get(CHAT).status());
        assertEquals(404, alice.delete(CHAT).status());
        assertEquals(404, alice.get("/v1/runs/" + run).status());
        assertEquals(404, alice.post("/v1/runs/" + run + "/resume", "").status());
        List<RunId> left = counting.written.stream().filter(store::exists).toList();
        assertEquals(1, left.size(), "only the idempotency key: " + left);
        assertFalse(store.read(left.getFirst()).toString().contains("private"));
    }

    @Test
    void neverRunsADeletedRunAgain() {
        LangbraidServer server = start(saver(store), store);
        Http alice = http(server, "alice");
        Http.Response started = say(alice, "a", "chat-1", "Idempotency-Key", "k");
        String run = id(started);
        approve(alice, run);
        assertEquals(204, alice.delete(CHAT).status());

        LangbraidServer restarted = start(saver(store), store);
        for (Http http : List.of(alice, http(restarted, "alice"))) {
            Http.Response retried = say(http, "a", "chat-1", "Idempotency-Key", "k");
            assertEquals(410, retried.status(), retried.body());
            assertEquals("run_deleted", retried.json().path("error").asText());
            assertEquals(422, say(http, "b", "chat-1", "Idempotency-Key", "k").status());
            assertEquals(404, http.post("/v1/runs/" + run + "/resume", "").status());
            assertEquals(404, http.get(CHAT).status());
        }
        assertEquals(1, saved.get());
    }

    /** The application deleted it without telling the server. */
    @Test
    void neverRunsARunAgainWhoseJournalIsGone() {
        Http alice = http(start(saver(store), store), "alice");
        String body = "{\"target\":\"agent\",\"input\":\"a\"}";
        String run = id(alice.post("/v1/runs", body, "Idempotency-Key", "k"));
        approve(alice, run);

        store.delete(new RunId(run));

        assertEquals("deleted", alice.get("/v1/runs/" + run).json().path("status").asText());
        assertEquals(409, alice.post("/v1/runs/" + run + "/resume", "").status());
        assertEquals(410, alice.post("/v1/runs", body, "Idempotency-Key", "k").status());
        assertEquals(1, saved.get());
    }

    @Test
    void repeatsADeletionThatStoppedAtAnyWrite() {
        for (int stopAt = 0; ; stopAt++) {
            InMemoryRunStore inner = new InMemoryRunStore();
            saved.set(0);
            Http first = http(start(saver(inner), inner), "alice");
            String run = id(say(first, "a", "chat-1", "Idempotency-Key", "k"));
            approve(first, run);
            Counting stopping = new Counting(inner, stopAt);
            Http dying = http(start(saver(stopping), stopping), "alice");

            int status = dying.delete(CHAT).status();

            String at = "stopped at write " + stopAt;
            Http alice = http(start(saver(inner), inner), "alice");
            if (status == 204) {
                assertTrue(stopAt > 6, at);
                break;
            }
            assertEquals(500, status, at);
            Http.Response retried = say(alice, "a", "chat-1", "Idempotency-Key", "k");
            assertTrue(Set.of(200, 410).contains(retried.status()), at + retried);
            alice.post("/v1/runs/" + run + "/resume", "");
            int repeated = alice.delete(CHAT).status();
            assertEquals(204, repeated, at);
            assertEquals(404, alice.get(CHAT).status(), at);
            assertEquals(410, say(alice, "a", "chat-1", "Idempotency-Key", "k").status(), at);
            assertEquals(1, saved.get(), at);
        }
    }

    /** Dies at every write of a start, and retries it with the same key on a new server. */
    @Test
    void aRetriedStartNeverAddsASecondTurn() {
        for (int stopAt = 0; ; stopAt++) {
            InMemoryRunStore inner = new InMemoryRunStore();
            ScriptedModel model = ScriptedModel.byTurn(text("One"), text("Two"), text("Three"));
            Http before = http(start(agent(inner, model), inner), "alice");
            finish(before, say(before, "a", "chat-1"));
            Counting dying = new Counting(inner, stopAt);
            Http alice = http(start(agent(dying, model), dying), "alice");
            Http.Response started = say(alice, "b", "chat-1", "Idempotency-Key", "k");
            if (started.status() < 300) {
                awaitNot(alice, id(started), "running");
            }
            boolean died = dying.stopped;

            Http after = http(start(agent(inner, model), inner), "alice");
            Http.Response retried = say(after, "b", "chat-1", "Idempotency-Key", "k");

            String at = "stopped at write " + stopAt + ": " + retried.body();
            assertTrue(retried.status() == 200 || stopAt == 0 && retried.status() == 201, at);
            String run = id(retried);
            if (awaitNot(after, run, "running").equals("interrupted")) {
                assertEquals(202, after.post("/v1/runs/" + run + "/resume", "").status(), at);
            }
            awaitStatus(after, run, "completed");
            assertEquals(run, id(say(after, "b", "chat-1", "Idempotency-Key", "k")), at);
            JsonNode turns = after.get(CHAT).json().path("turns");
            assertEquals(2, turns.size(), at);
            assertEquals(run, turns.at("/1/id").asText(), at);
            if (!died) {
                assertTrue(stopAt > 8, at);
                break;
            }
        }
    }

    @Test
    void aTurnThatNeverStartedStaysOutOnceAnotherOvertookIt() {
        ScriptedModel model = ScriptedModel.byTurn(text("One"), text("Two"));
        // The key, the accepted run and the turn are saved, and the run's first entry is not.
        Counting dying = new Counting(store, 3);
        Http alice = http(start(agent(dying, model), dying), "alice");
        say(alice, "lost", "chat-1", "Idempotency-Key", "k");
        alice = http(start(agent(store, model), store), "alice");
        finish(alice, say(alice, "b", "chat-1"));

        Http.Response retried = say(alice, "lost", "chat-1", "Idempotency-Key", "k");

        assertEquals(200, retried.status(), retried.body());
        assertEquals("cancelled", retried.json().path("status").asText());
        assertEquals(2, alice.get(CHAT).json().path("turns").size());
        assertEquals(1, model.requests().size());
        assertEquals(204, alice.delete(CHAT).status());
    }

    @Test
    void saysWhenAConversationHasLostATurn() {
        Counting counting = new Counting(store, Integer.MAX_VALUE);
        Http alice = http(start(agent(counting,
                ScriptedModel.byTurn(text("One"), text("Two"))), counting), "alice");
        String run = finish(alice, say(alice, "a", "chat-1"));
        store.delete(new RunId(run));

        Http.Response refused = say(alice, "unsaid", "chat-1", "Idempotency-Key", "k");

        assertEquals(409, refused.status());
        assertEquals("conversation_incomplete", refused.json().path("error").asText());
        assertFalse(counting.written.stream().filter(store::exists)
                .anyMatch(id -> store.read(id).toString().contains("unsaid")),
                "a refused message isn't kept");
        assertEquals("deleted", alice.get(CHAT).json().at("/turns/0/status").asText());
        assertEquals(204, alice.delete(CHAT).status());
    }

    @Test
    void refusesToDeleteWhatItMayNotOrCannot() {
        RunStore keeping = new RunStore() {
            @Override
            public void append(RunId run, long expectedSequence, List<JournalEntry> entries) {
                store.append(run, expectedSequence, entries);
            }

            @Override
            public List<JournalEntry> read(RunId run) {
                return store.read(run);
            }
        };
        // Either store can be the one that can't.
        for (boolean servers : List.of(true, false)) {
            Agent<String> agent = agent(servers ? store : keeping, ScriptedModel.of(text("One")));
            Http alice = http(start(agent, servers ? keeping : store), "alice");
            String id = servers ? "chat-1" : "chat-2";
            finish(alice, say(alice, "a", id));
            Http.Response refused = alice.delete("/v1/conversations/" + id);
            assertEquals(501, refused.status(), refused.body());
            assertEquals("completed", alice.get("/v1/conversations/" + id).json()
                    .at("/turns/0/status").asText());
        }
        RunAccess audited = new RunAccess() {
            @Override
            public boolean canDelete(Caller caller, RunInfo run) {
                return false;
            }
        };
        Http alice = http(start(agent(store, ScriptedModel.of()), store, audited), "alice");
        assertEquals(403, alice.delete(CHAT).status());
        assertEquals(200, alice.get(CHAT).status());
    }

    @Test
    void aTurnOfAnAgentThatIsNoLongerServedCanBeCancelled() {
        Http before = http(start(saver(store), store), "alice");
        String paused = id(say(before, "a", "chat-1"));
        awaitStatus(before, paused, "awaiting_decision");
        Agent<String> successor = Agent.builder("successor")
                .model(ScriptedModel.of(text("Two"))).store(store).build();
        LangbraidServer server = start(successor, store);
        Http alice = http(server, "alice");
        assertEquals(409, alice.delete(CHAT).status());
        assertEquals("awaiting_decision",
                alice.get(CHAT).json().at("/turns/0/status").asText());

        assertEquals(404, http(server, "bob").post("/v1/runs/" + paused + "/cancel", "").status());
        Http.Response cancelled = alice.post("/v1/runs/" + paused + "/cancel", "");

        assertEquals(202, cancelled.status(), cancelled.body());
        finish(alice, alice.post("/v1/runs",
                "{\"target\":\"successor\",\"input\":\"b\",\"conversation\":\"chat-1\"}"));
        assertEquals(204, alice.delete(CHAT).status());
    }

    @Test
    void theSameRequestSentTwiceAtOnceIsOneTurn() throws Exception {
        ScriptedReply[] replies = new ScriptedReply[20];
        java.util.Arrays.fill(replies, text("Yes"));
        Http alice = http(start(agent(store, ScriptedModel.byTurn(replies)), store), "alice");
        for (int i = 0; i < replies.length; i++) {
            String key = "k" + i;
            List<Http.Response> answers = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int sender = 0; sender < 3; sender++) {
                threads.add(Thread.ofVirtual().start(() -> answers.add(
                        say(alice, "a", "chat-1", "Idempotency-Key", key))));
            }
            for (Thread thread : threads) {
                thread.join();
            }
            assertEquals(1, answers.stream().map(ConversationsTest::id).distinct().count());
            finish(alice, answers.getFirst());
        }
        assertEquals(replies.length, alice.get(CHAT).json().path("turns").size());
    }

    /** As two agents do that each make their own store object for one database. */
    @Test
    void listsATurnOnceIfTwoStoresShareTheirData() {
        Agent<String> one = agent(store, ScriptedModel.of(text("One")));
        Agent<String> two = Agent.builder("two").model(ScriptedModel.of())
                .store(new Counting(store, Integer.MAX_VALUE)).build();
        LangbraidServer server = LangbraidServer.builder().agent(one).agent(two)
                .authenticator(users()).store(store).bind("127.0.0.1", 0).start();
        servers.add(server);
        Http alice = http(server, "alice");
        finish(alice, say(alice, "a", "chat-1"));

        assertEquals(1, alice.get(CHAT).json().path("turns").size());
        assertEquals(204, alice.delete(CHAT).status());
        assertEquals(404, alice.get(CHAT).status());
    }

    /** The application's own code can take a turn in a client's conversation. */
    @Test
    void anApplicationCanContinueAClientsConversation() {
        Agent<String> agent = agent(store, ScriptedModel.of(text("One"), text("Two")));
        Http alice = http(start(agent, store), "acme-alice");
        finish(alice, say(alice, "a", "chat-1"));

        agent.run("b", RunOptions.defaults().withUser("alice").withTenant("acme")
                .withConversation(new Caller("alice", "acme").conversation("chat-1")));

        JsonNode turns = alice.get(CHAT).json().path("turns");
        assertEquals("Two", turns.at("/1/output/value").asText(), turns.toString());
        assertEquals(204, alice.delete(CHAT).status());
        assertTrue(new Conversations(store)
                .read(new Caller("alice", "acme").conversation("chat-1")).isEmpty());
    }

    /** What 0.1.1 wrote: no tenant, conversation or key in the run's entry. */
    @Test
    void readsRunsThatWereStoredBeforeTenants() {
        LangbraidServer first = start(agent(store, ScriptedModel.of(text("One"))), store);
        Http alice = http(first, "alice");
        String run = finish(alice, alice.post("/v1/runs",
                "{\"target\":\"agent\",\"input\":\"a\"}"));
        String accepted = store.read(new RunId("langbraid-server/run/" + run))
                .getFirst().dataJson();
        assertTrue(accepted.matches("\\{\"runId\":\"[^\"]+\",\"target\":\"agent\","
                + "\"owner\":\"alice\",\"input\":\"[^}]+\",\"requestHash\":\"[0-9a-f]{64}\"}"),
                accepted);

        LangbraidServer second = start(agent(store, ScriptedModel.of()), store);
        assertEquals(200, http(second, "alice").get("/v1/runs/" + run).status());
        assertEquals(404, http(second, "acme-alice").get("/v1/runs/" + run).status());
    }

    private Agent<String> agent(RunStore agentStore, ScriptedModel model) {
        return Agent.builder("agent").model(model).store(agentStore).build();
    }

    /** Saves something, once that is approved, and answers. */
    private Agent<String> saver(RunStore agentStore) {
        return Agent.builder("agent").store(agentStore)
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "save", "{\"id\":\"7\"}")), text("Saved"),
                        text("Again")))
                .tools(Tools.of("save", "Saves an item", Item.class, ToolEffect.SIDE_EFFECT,
                        (item, context) -> {
                            saved.incrementAndGet();
                            if (context.tenant() != null) {
                                tenants.add(context.tenant());
                            }
                            return "saved";
                        }))
                .requireApproval("save").build();
    }

    private LangbraidServer start(Agent<String> agent, RunStore serverStore) {
        return start(agent, serverStore, RunAccess.OWNER_ONLY);
    }

    private LangbraidServer start(Agent<String> agent, RunStore serverStore, RunAccess access) {
        LangbraidServer server = LangbraidServer.builder().agent(agent).authenticator(users())
                .access(access).store(serverStore).bind("127.0.0.1", 0).start();
        servers.add(server);
        return server;
    }

    private static Authenticator users() {
        return Authenticator.bearerCallers(CALLERS::get);
    }

    private static Http http(LangbraidServer server, String token) {
        return new Http(server.uri(), token);
    }

    private static Http.Response say(
            Http user, String input, String conversation, String... headers) {
        return user.post("/v1/runs", "{\"target\":\"agent\",\"input\":\"" + input
                + "\",\"conversation\":\"" + conversation + "\"}", headers);
    }

    private static String id(Http.Response started) {
        assertTrue(started.status() < 300, started.body());
        return started.json().path("id").asText();
    }

    private static String finish(Http user, Http.Response started) {
        String run = id(started);
        awaitStatus(user, run, "completed");
        return run;
    }

    private static void approve(Http user, String run) {
        String call = awaitStatus(user, run, "awaiting_decision").at("/pending/0/callId").asText();
        user.post("/v1/runs/" + run + "/decisions", "{\"decisions\":[{\"callId\":\"" + call
                + "\",\"outcome\":\"approve\"}]}");
        awaitStatus(user, run, "completed");
    }

    private static String awaitNot(Http user, String run, String status) {
        while (true) {
            String now = user.get("/v1/runs/" + run).json().path("status").asText();
            if (!now.equals(status)) {
                return now;
            }
            Thread.onSpinWait();
        }
    }

    /** Remembers what was written, and stops, as if its process had died, at a given write. */
    private static final class Counting implements RunStore {

        private final RunStore inner;
        private final Set<RunId> written = ConcurrentHashMap.newKeySet();
        private int left;
        private volatile boolean stopped;

        Counting(RunStore inner, int left) {
            this.inner = inner;
            this.left = left;
        }

        @Override
        public synchronized void append(
                RunId run, long expectedSequence, List<JournalEntry> entries) {
            count();
            written.add(run);
            inner.append(run, expectedSequence, entries);
        }

        @Override
        public List<JournalEntry> read(RunId run) {
            return inner.read(run);
        }

        @Override
        public synchronized void delete(RunId run) {
            count();
            inner.delete(run);
        }

        private void count() {
            if (stopped || left-- <= 0) {
                stopped = true;
                throw new IllegalStateException("The process died");
            }
        }
    }
}
