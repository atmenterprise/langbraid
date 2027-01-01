// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;

/**
 * The open connections to servers. Each HTTP connection, and so each MCP session, belongs to one
 * server, one tenant and one credential, and is never used for another. A server started as a
 * process has one connection.
 *
 * <p>A connection is opened when it is first needed, checked before it is used after a rest or a
 * failure, and opened again if it was lost. HTTP connections are closed when they are idle, when
 * their credential is replaced, or to make room for others.
 */
public final class ConnectionPool implements AutoCloseable {

    /** How many users' latest credentials are remembered, to notice when one is replaced. */
    private static final int REMEMBERED = 10_000;
    private static final int LONGEST_MESSAGE = 2_000;
    private static final Duration LONGEST_CHECK = Duration.ofSeconds(10);
    private static final Duration LONGEST_TOKEN_WAIT = Duration.ofSeconds(30);

    /**
     * @param most the most HTTP connections open at once
     * @param idle how long an HTTP connection may be unused before it is closed
     * @param checkAfter how long a connection may be unused before it is checked
     * @param timeout how long to wait for a request, or for room
     */
    public record Limits(int most, Duration idle, Duration checkAfter, Duration timeout) {}

    /** A server's address, without a credential, and where its credentials come from. */
    public record Endpoint(McpConnection.Address address, Credential.Source credentials) {

        boolean isHttp() {
            return address instanceof McpConnection.Address.Http;
        }
    }

    private final Map<String, Endpoint> endpoints;
    private final Function<McpConnection.Address, McpConnection> connector;
    private final Limits limits;
    private final SecretKeySpec hashKey;
    private final HttpClient tokenClient = HttpClient.newBuilder()
            // A redirect could take the client's secret to another host.
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ReentrantLock lock = new ReentrantLock();
    /** Signalled when there may be room for another connection. */
    private final Condition changed = lock.newCondition();
    /** Signalled when the pool closes. */
    private final Condition closing = lock.newCondition();
    private final Map<Key, Entry> entries = new HashMap<>();
    /** Every connection that is open or being opened. */
    private final Set<Link> links = new HashSet<>();
    /** The credential each user last had, the least recently used first. */
    private final LinkedHashMap<Holder, Key> latest = new LinkedHashMap<>(16, 0.75f, true);
    private boolean sweeping;
    private boolean closed;

    public ConnectionPool(Map<String, Endpoint> endpoints,
            Function<McpConnection.Address, McpConnection> connector, Limits limits) {
        this.endpoints = Map.copyOf(endpoints);
        this.connector = connector;
        this.limits = limits;
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        this.hashKey = new SecretKeySpec(random, "HmacSHA256");
    }

    /**
     * Sends a request on the run's connection to a server. If the request certainly wasn't
     * processed, because the server couldn't be reached or no longer knew the session, it is
     * sent once more on a new connection. If its answer was lost, that happens only if it is
     * repeatable.
     *
     * @param run the run that asks, or null if there is none
     * @param repeatable whether the request can be processed twice without harm
     * @param what names the request in errors
     * @throws IllegalStateException if the server can't be reached
     * @throws OutcomeUnknownException if it isn't repeatable, and may or may not have been
     *         processed
     */
    public <T> T use(String server, RunContext run, boolean repeatable, String what,
            Function<McpConnection, T> request) {
        for (boolean again = false;; again = true) {
            Link link = lease(server, run);
            try {
                return request.apply(link.connection);
            } catch (RuntimeException e) {
                Outcome outcome = Outcome.of(e);
                failed(link, outcome);
                boolean mayRepeat = outcome.notProcessed()
                        || repeatable && (outcome == Outcome.UNKNOWN
                                || outcome == Outcome.BAD_REQUEST);
                if (again || !mayRepeat || Thread.currentThread().isInterrupted()) {
                    throw described(server, what, repeatable, outcome, e);
                }
            } finally {
                release(link);
            }
        }
    }

    private static RuntimeException described(String server, String what, boolean repeatable,
            Outcome outcome, RuntimeException failure) {
        String message = shortened(failure);
        boolean unknown = outcome == Outcome.UNKNOWN || outcome == Outcome.TIMED_OUT;
        if (unknown && !repeatable) {
            return new OutcomeUnknownException("MCP server " + server + " didn't confirm " + what
                    + ", so it isn't known whether it took effect. Check before trying again. ("
                    + message + ")", failure);
        }
        if (outcome == Outcome.SESSION_LOST) {
            return new IllegalStateException("MCP server " + server + " refused " + what
                    + " with HTTP 404, also in a new session", failure);
        }
        if (outcome == Outcome.BAD_REQUEST) {
            return new IllegalStateException("MCP server " + server + " refused " + what + ": "
                    + Texts.shorten(innermostMessage(failure), LONGEST_MESSAGE), failure);
        }
        return Objects.equals(message, failure.getMessage())
                ? failure
                : new IllegalStateException(message, failure);
    }

    /** What the client itself said, without the SDK's wrappers and their class names. */
    private static String innermostMessage(Throwable failure) {
        Throwable innermost = failure;
        for (int depth = 0; innermost.getCause() != null && depth < 20; depth++) {
            innermost = innermost.getCause();
        }
        return String.valueOf(innermost.getMessage());
    }

    private static String shortened(RuntimeException failure) {
        String message = failure.getMessage();
        return message == null ? null : Texts.shorten(message, LONGEST_MESSAGE);
    }

    /** Finds, checks or opens the run's connection, and holds it until it is released. */
    private Link lease(String server, RunContext run) {
        Endpoint endpoint = endpoints.get(server);
        // This may call the application, so not while holding the lock.
        Credential credential = endpoint.credentials().of(run);
        Key key = new Key(server, endpoint.isHttp() && run != null ? run.tenant() : null,
                hash(credential.identity()));
        Holder holder = endpoint.credentials().perRun()
                ? new Holder(server, run.tenant(), run.user(), run.agentName())
                : null;
        while (true) {
            Link link;
            CompletableFuture<Boolean> ready;
            Work work = Work.NONE;
            lock.lock();
            try {
                Entry entry = entry(key, endpoint, credential, holder);
                if (entry.link == null) {
                    entry.link = new Link(entry);
                    links.add(entry.link);
                    work = Work.CONNECT;
                } else if (entry.link.needsCheck(limits.checkAfter())) {
                    entry.link.ready = new CompletableFuture<>();
                    entry.link.suspect = false;
                    work = Work.CHECK;
                }
                link = entry.link;
                link.leases++;
                ready = link.ready;
                if (entry.http && !sweeping) {
                    sweeping = true;
                    Thread.ofVirtual().name("langbraid-mcp-idle").start(this::sweep);
                }
            } finally {
                lock.unlock();
            }
            boolean usable = false;
            try {
                usable = switch (work) {
                    case CONNECT -> connect(server, link, ready);
                    case CHECK -> check(link, ready);
                    case NONE -> await(ready, link);
                };
            } finally {
                if (!usable) {
                    release(link);
                }
            }
            if (usable) {
                return link;
            }
        }
    }

    /** Finds or makes the entry for a key, once there is room for its connection. */
    private Entry entry(Key key, Endpoint endpoint, Credential credential, Holder holder) {
        long deadline = System.nanoTime() + limits.timeout().toNanos();
        while (true) {
            checkOpen();
            Entry entry = entries.get(key);
            if (entry != null && entry.link != null || !endpoint.isHttp() || makeRoom()) {
                if (entry == null) {
                    entry = new Entry(key, endpoint, credential.open(tokenClient,
                            shorter(limits.timeout(), LONGEST_TOKEN_WAIT)));
                    entries.put(key, entry);
                }
                if (holder != null) {
                    hold(holder, entry);
                }
                return entry;
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new IllegalStateException("All " + limits.most()
                        + " connections to MCP servers are in use");
            }
            try {
                changed.awaitNanos(left);
            } catch (InterruptedException e) {
                throw interrupted();
            }
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The MCP servers are closed");
        }
    }

    /** Closes the connection that was unused for longest if there are too many. */
    private boolean makeRoom() {
        List<Link> open = links.stream().filter(link -> link.entry.http).toList();
        if (open.size() < limits.most()) {
            return true;
        }
        Link oldest = null;
        for (Link link : open) {
            if (link.leases == 0
                    && (oldest == null || link.lastUsed - oldest.lastUsed < 0)) {
                oldest = link;
            }
        }
        if (oldest == null) {
            return false;
        }
        remove(oldest.entry);
        return true;
    }

    /**
     * Notes that a user now has this credential. The connection of the one before is closed
     * once unused, unless another user of the tenant still has that credential.
     */
    private void hold(Holder holder, Entry entry) {
        Key before = latest.put(holder, entry.key);
        entry.holders.add(holder);
        if (before != null && !before.equals(entry.key)) {
            Entry replaced = entries.get(before);
            if (replaced != null && replaced.holders.remove(holder)
                    && replaced.holders.isEmpty()) {
                remove(replaced);
            }
        }
        if (latest.size() > REMEMBERED) {
            Map.Entry<Holder, Key> eldest = latest.entrySet().iterator().next();
            Entry held = entries.get(eldest.getValue());
            if (held != null) {
                held.holders.remove(eldest.getKey());
            }
            latest.remove(eldest.getKey());
        }
    }

    /** Opens the connection for everyone who waits for it. */
    private boolean connect(String server, Link link, CompletableFuture<Boolean> ready) {
        boolean connected = false;
        try {
            McpConnection opened = Objects.requireNonNull(open(link.entry), "connection");
            lock.lock();
            try {
                link.connection = opened;
                link.lastUsed = System.nanoTime();
                checkOpen();
            } finally {
                lock.unlock();
            }
            connected = true;
            return true;
        } catch (RuntimeException e) {
            IllegalStateException failure = new IllegalStateException(
                    "Can't connect to MCP server " + server + ": " + shortened(e), e);
            // Others shouldn't fail because the run that was connecting was stopped.
            link.failure = Thread.currentThread().isInterrupted() ? null : failure;
            throw failure;
        } finally {
            if (!connected) {
                discard(link);
            }
            ready.complete(connected);
        }
    }

    private McpConnection open(Entry entry) {
        if (!(entry.address instanceof McpConnection.Address.Http http)) {
            return connector.apply(entry.address);
        }
        if (entry.authorization.isPresent()) {
            // Fails here if there is no token, rather than in each of the SDK's clients.
            entry.authorization.value();
        }
        return connector.apply(new McpConnection.Address.Http(http.uri(), entry.authorization));
    }

    /** Makes sure that a connection still works, and gives it up otherwise. */
    private boolean check(Link link, CompletableFuture<Boolean> ready) {
        boolean works = false;
        try {
            ping(link.connection);
            works = true;
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                // This says nothing about the connection, so the next request checks it.
                works = true;
                suspect(link);
                throw e;
            }
            works = Outcome.of(e) == Outcome.ANSWERED;
        } finally {
            if (!works) {
                discard(link);
            }
            ready.complete(works);
        }
        return works;
    }

    /**
     * Pings with a short timeout of its own, since the SDK doesn't notice at once that a server's
     * process has ended.
     */
    private void ping(McpConnection connection) {
        FutureTask<Void> ping = new FutureTask<>(connection::ping, null);
        Thread thread = Thread.ofVirtual().name("langbraid-mcp-check").start(ping);
        try {
            ping.get(shorter(limits.timeout(), LONGEST_CHECK).toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            thread.interrupt();
            throw interrupted();
        } catch (TimeoutException e) {
            thread.interrupt();
            throw new IllegalStateException("The server didn't answer a check", e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException failure
                    ? failure
                    : new IllegalStateException(e.getCause());
        }
    }

    /** Waits for another thread that connects or checks. */
    private static boolean await(CompletableFuture<Boolean> ready, Link link) {
        try {
            if (ready.get()) {
                return true;
            }
        } catch (InterruptedException e) {
            throw interrupted();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
        IllegalStateException failure = link.failure;
        if (failure != null) {
            throw new IllegalStateException(failure.getMessage(), failure.getCause());
        }
        return false;
    }

    private void failed(Link link, Outcome outcome) {
        switch (outcome) {
            case ANSWERED, NOT_TRIED -> { }
            case SESSION_LOST -> discard(link);
            case BAD_REQUEST, NOT_SENT, TIMED_OUT, UNKNOWN -> suspect(link);
        }
    }

    /** Has the connection checked before it is used again. */
    private void suspect(Link link) {
        lock.lock();
        try {
            link.suspect = true;
        } finally {
            lock.unlock();
        }
    }

    private void discard(Link link) {
        lock.lock();
        try {
            drop(link);
        } finally {
            lock.unlock();
        }
    }

    private void release(Link link) {
        lock.lock();
        try {
            link.leases--;
            link.lastUsed = System.nanoTime();
            closeIfUnused(link);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Forgets an entry, with its tokens, and closes its connection once it is unused. */
    private void remove(Entry entry) {
        entries.remove(entry.key, entry);
        if (entry.link != null) {
            drop(entry.link);
        }
    }

    /** Uses a connection no more. The entry stays, so that the next one has its tokens. */
    private void drop(Link link) {
        link.dropped = true;
        if (link.entry.link == link) {
            link.entry.link = null;
            link.entry.lastUsed = System.nanoTime();
        }
        closeIfUnused(link);
    }

    private void closeIfUnused(Link link) {
        if (link.dropped && link.leases == 0 && links.remove(link)) {
            changed.signalAll();
            if (link.connection != null) {
                // Closing can wait for the server, and nobody needs to wait for that.
                closer(link);
            }
        }
    }

    private static Thread closer(Link link) {
        return Thread.ofVirtual().name("langbraid-mcp-close").start(() -> {
            try {
                link.connection.close();
            } catch (RuntimeException e) {
                // The server has gone, which is what closing wants.
            }
        });
    }

    /** Closes HTTP connections that nobody has used for a while, until there are none. */
    private void sweep() {
        long idle = limits.idle().toNanos();
        lock.lock();
        try {
            while (!closed && entries.values().stream().anyMatch(entry -> entry.http)) {
                closing.awaitNanos(Math.max(idle / 2, TimeUnit.MILLISECONDS.toNanos(1)));
                long now = System.nanoTime();
                List.copyOf(entries.values()).stream()
                        .filter(entry -> entry.http && entry.isIdle(now, idle))
                        .forEach(this::remove);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            sweeping = false;
            lock.unlock();
        }
    }

    /** How many connections are open or being opened. */
    public int size() {
        lock.lock();
        try {
            return links.size();
        } finally {
            lock.unlock();
        }
    }

    /** Closes every connection, also those in use, and waits for that. */
    @Override
    public void close() {
        List<Thread> closers;
        lock.lock();
        try {
            closed = true;
            List<Link> open = links.stream().filter(link -> link.connection != null).toList();
            open.forEach(links::remove);
            closers = open.stream().map(ConnectionPool::closer).toList();
            // Those being opened close themselves.
            new ArrayList<>(entries.values()).forEach(this::remove);
            latest.clear();
            changed.signalAll();
            closing.signalAll();
        } finally {
            lock.unlock();
        }
        try {
            for (Thread closer : closers) {
                closer.join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        tokenClient.shutdownNow();
    }

    /** Tells credentials apart without keeping them. The key is random for each pool. */
    private String hash(String identity) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hashKey);
            return HexFormat.of().formatHex(
                    mac.doFinal(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Every Java platform has HmacSHA256", e);
        }
    }

    private static Duration shorter(Duration a, Duration b) {
        return a.compareTo(b) < 0 ? a : b;
    }

    private static IllegalStateException interrupted() {
        Thread.currentThread().interrupt();
        return new IllegalStateException("Interrupted while waiting for an MCP connection");
    }

    /** What a thread that takes a connection has to do first. */
    private enum Work { CONNECT, CHECK, NONE }

    /** @param credential a keyed hash of the credential */
    private record Key(String server, String tenant, String credential) {

        @Override
        public String toString() {
            return server;
        }
    }

    /** Whose credential it is, as far as an application is likely to tell runs apart. */
    private record Holder(String server, String tenant, String user, String agent) {}

    /** A server as one tenant with one credential sees it. Guarded by the lock. */
    private static final class Entry {

        private final Key key;
        private final McpConnection.Address address;
        private final boolean http;
        private final Authorization authorization;
        /** The users whose latest credential this is, as far as they are remembered. */
        private final Set<Holder> holders = new HashSet<>();
        /** The connection to use, or null if it has to be opened. */
        private Link link;
        /** When the entry last had a connection. */
        private long lastUsed;

        Entry(Key key, Endpoint endpoint, Authorization authorization) {
            this.key = key;
            this.address = endpoint.address();
            this.http = endpoint.isHttp();
            this.authorization = authorization;
        }

        boolean isIdle(long now, long idle) {
            return link == null
                    ? now - lastUsed >= idle
                    : link.leases == 0 && now - link.lastUsed >= idle;
        }
    }

    /** One connection. Guarded by the lock, except for the volatile fields. */
    private static final class Link {

        private final Entry entry;
        /** False if the connection can't be used. Then {@code failure} may say why. */
        private CompletableFuture<Boolean> ready = new CompletableFuture<>();
        private volatile McpConnection connection;
        private volatile IllegalStateException failure;
        private int leases;
        private long lastUsed = System.nanoTime();
        private boolean suspect;
        private boolean dropped;

        Link(Entry entry) {
            this.entry = entry;
        }

        boolean needsCheck(Duration after) {
            return ready.isDone() && (suspect
                    || leases == 0 && System.nanoTime() - lastUsed >= after.toNanos());
        }
    }
}
