// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.MODERN;
import static uk.appsthatmatter.langbraid.mcp.LocalMcpServer.STANDARD;
import static uk.appsthatmatter.langbraid.mcp.McpTestRuns.eventually;
import static uk.appsthatmatter.langbraid.mcp.McpTestRuns.run;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.text;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCall;
import static uk.appsthatmatter.langbraid.test.ScriptedReply.toolCalls;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

/** Runs of different tenants, each with its own credentials, on one local server. */
@Timeout(60)
class McpTenantsTest {

    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable each : open.reversed()) {
            each.close();
        }
    }

    private LocalMcpServer server(String revision) {
        LocalMcpServer server = new LocalMcpServer(revision);
        open.add(server);
        return server;
    }

    private McpServers build(McpServers.Builder builder) {
        McpServers mcp = builder.timeout(Duration.ofSeconds(20)).build();
        open.add(mcp);
        return mcp;
    }

    private final Map<String, String> tokens = new ConcurrentHashMap<>(Map.of(
            "acme", "s3cr3t-of-acme-0123456789", "bolt", "s3cr3t-of-bolt-0123456789"));

    private McpServers.Builder perTenant(LocalMcpServer server) {
        tokens.values().forEach(token -> server.accepted.add("Bearer " + token));
        return McpServers.builder()
                .http("local", server.uri())
                .authorization("local", run -> {
                    String token = tokens.get(run.tenant());
                    return token == null ? null : "Bearer " + token;
                })
                .allow("local", "whoami");
    }

    /** A release criterion. */
    @ParameterizedTest
    @ValueSource(strings = {MODERN, STANDARD})
    void twoTenantsNeverShareASession(String revision) throws Exception {
        LocalMcpServer server = server(revision);
        McpServers mcp = build(perTenant(server));
        InMemoryRunStore store = new InMemoryRunStore();
        Agent<String> agent = Agent.builder("local")
                .model(ScriptedModel.byTurn(
                        toolCalls(toolCall("1", "whoami", "{}")), text("Done")))
                .toolProvider(mcp.toolProvider("local"))
                .store(store)
                .build();

        List<RunResult<String>> results = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<RunResult<String>>> running = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                String tenant = i % 2 == 0 ? "acme" : "bolt";
                running.add(threads.submit(() ->
                        agent.run("Go", RunOptions.defaults().withTenant(tenant))));
            }
            for (Future<RunResult<String>> each : running) {
                results.add(each.get());
            }
        }

        for (RunResult<String> result : results) {
            assertInstanceOf(RunResult.Completed.class, result);
            String journal = store.read(result.run()).toString();
            assertTrue(journal.contains("whoami for [redacted]"), journal);
            assertFalse(journal.contains("s3cr3t"), journal);
        }
        assertEquals(List.of(), server.violations);
        assertEquals(2, server.connections(), "one for each tenant");
        tokens.forEach((tenant, token) -> assertEquals(10, server.calls.stream()
                .filter(call -> call.endsWith(token)).count(), tenant));
        if (revision.equals(STANDARD)) {
            assertEquals(Map.of("Bearer " + tokens.get("acme"), 1L,
                    "Bearer " + tokens.get("bolt"), 1L), sessionsByCredential(server));
        }
    }

    private static Map<String, Long> sessionsByCredential(LocalMcpServer server) {
        return server.sessions.values().stream()
                .collect(Collectors.groupingBy(each -> each, Collectors.counting()));
    }

    @Test
    void tenantsWithTheSameCredentialHaveSeparateSessions() throws Exception {
        LocalMcpServer server = server(STANDARD);
        tokens.put("bolt", tokens.get("acme"));
        McpServers mcp = build(perTenant(server));
        Tool tool = mcp.tools("local", run("acme")).getFirst();
        tool.call("{}", run("acme"));
        tool.call("{}", run("bolt"));
        assertEquals(2, server.sessions.size());

        // That is also so when the application has one credential for all.
        LocalMcpServer other = server(STANDARD);
        McpServers fixed = build(McpServers.builder().http("local", other.uri())
                .authorization("local", "Bearer s3cr3t").allow("local", "whoami"));
        Tool shared = fixed.tools("local", run("acme")).getFirst();
        shared.call("{}", run("acme"));
        shared.call("{}", run("bolt"));
        assertEquals(2, other.sessions.size());
    }

    @Test
    void aToolUsesTheCredentialsOfTheRunThatCallsIt() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(perTenant(server));
        Tool ofAcme = mcp.tools("local", run("acme")).getFirst();
        ofAcme.call("{}", run("bolt"));
        assertEquals(List.of("whoami for Bearer " + tokens.get("bolt")), server.calls);
        assertEquals(List.of(), server.violations);
    }

    @Test
    void failsWithoutATenantOrACredential() {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(perTenant(server));
        mcp.tools("local", run("acme"));
        int before = server.requests.size();

        assertMessage("needs a run", () -> mcp.tools("local"));
        assertMessage("has no tenant", () -> mcp.tools("local", run(null)));
        assertMessage("no credentials", () -> mcp.tools("local", run("unknown")));
        tokens.put("bolt", "line\nbreak s3cr3t");
        assertMessage("can't be used", () -> mcp.tools("local", run("bolt")));
        assertEquals(before, server.requests.size(), "nobody was asked");

        McpServers failing = build(McpServers.builder().http("local", server.uri())
                .authorization("local", run -> {
                    throw new IllegalArgumentException("s3cr3t");
                }).allow("local", "whoami"));
        assertMessage("IllegalArgumentException", () -> failing.tools("local", run("acme")));

        Agent<String> agent = Agent.builder("local").model(ScriptedModel.of(text("Hi")))
                .toolProvider(mcp.toolProvider("local")).build();
        AgentException e = assertThrows(AgentException.class, () -> agent.run("Go"));
        assertTrue(e.getMessage().contains("has no tenant"), e.getMessage());
    }

    private static void assertMessage(String part, Runnable action) {
        IllegalStateException e = assertThrows(IllegalStateException.class, action::run);
        assertTrue(e.getMessage().contains(part), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
    }

    @Test
    void refusesCredentialsOverPlainHttp() {
        assertThrows(IllegalArgumentException.class, () -> McpServers.builder()
                .http("a", URI.create("http://a.example.com/mcp"))
                .authorization("a", run -> "Bearer x").build());
        assertThrows(IllegalArgumentException.class, () -> McpServers.builder()
                .stdio("a", "x").authorization("a", run -> "Bearer x").build());
    }

    @Test
    void connectsOnceWhenManyStartTogether() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(perTenant(server));
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String tenant = i % 2 == 0 ? "acme" : "bolt";
                all.add(threads.submit(() -> {
                    start.await();
                    return mcp.tools("local", run(tenant)).getFirst().call("{}", run(tenant));
                }));
            }
            start.countDown();
            for (Future<?> each : all) {
                each.get();
            }
        }
        assertEquals(2, server.connections());
        assertEquals(List.of(), server.violations);
    }

    @Test
    void usersOfATenantCanHaveTheirOwnCredentials() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(McpServers.builder().http("local", server.uri())
                .authorization("local", run -> "Bearer s3cr3t-" + run.user())
                .allow("local", "whoami"));
        for (int i = 0; i < 3; i++) {
            for (String user : List.of("ana", "ben")) {
                mcp.tools("local", run("acme", user)).getFirst()
                        .call("{}", run("acme", user));
            }
        }
        assertEquals(2, server.connections());
        assertEquals(Map.of("Bearer s3cr3t-ana", 1L, "Bearer s3cr3t-ben", 1L),
                sessionsByCredential(server));
        assertEquals(List.of(), server.violations);
    }

    @Test
    void aNewCredentialOpensANewConnectionAndClosesTheOldOneOnceUnused() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(perTenant(server));
        String old = "Bearer " + tokens.get("acme");
        Tool tool = mcp.tools("local", run("acme")).getFirst();
        server.callMillis = 600;
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> running = threads.submit(() -> tool.call("{}", run("acme")));
            eventually("the call started", () -> server.calls.size() == 1);
            tokens.put("acme", "s3cr3t-new-0123456789");
            server.accepted.add("Bearer s3cr3t-new-0123456789");
            mcp.tools("local", run("acme"));
            assertTrue(server.sessions.containsValue(old), "still in use");
            running.get();
        }
        eventually("the old session is closed", () -> !server.sessions.containsValue(old));
        assertEquals(1, mcp.openConnections());
        assertEquals(List.of(), server.violations);
    }

    @Test
    void closesIdleConnections() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(perTenant(server).idleTimeout(Duration.ofMillis(200)));
        mcp.tools("local", run("acme"));
        eventually("closed", () -> mcp.openConnections() == 0 && server.sessions.isEmpty());
        mcp.tools("local", run("acme"));
        assertEquals(2, server.connections());
    }

    @Test
    void keepsTheNumberOfConnectionsBounded() throws Exception {
        LocalMcpServer server = server(STANDARD);
        McpServers mcp = build(McpServers.builder().http("local", server.uri())
                .authorization("local", run -> "Bearer s3cr3t-" + run.tenant())
                .allow("local", "whoami").maxConnections(3));
        for (int i = 0; i < 10; i++) {
            mcp.tools("local", run("tenant-" + i));
            assertTrue(mcp.openConnections() <= 3);
        }
        eventually("the others are closed", () -> server.sessions.size() == 3);

        // With all of them in use, others wait for one.
        server.callMillis = 100;
        Tool tool = mcp.tools("local", run("tenant-0")).getFirst();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String tenant = "tenant-" + i;
                all.add(threads.submit(() -> tool.call("{}", run(tenant))));
            }
            for (Future<?> each : all) {
                each.get();
            }
        }
        assertEquals(12, server.calls.size());
        assertEquals(List.of(), server.violations);
    }
}
