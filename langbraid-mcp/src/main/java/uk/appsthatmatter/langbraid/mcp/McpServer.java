// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.mcp.internal.server.McpEndpoint;
import uk.appsthatmatter.langbraid.mcp.internal.server.Offer;
import uk.appsthatmatter.langbraid.mcp.internal.server.RunTools;
import uk.appsthatmatter.langbraid.mcp.internal.server.ServedRuns;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunContext;
import uk.appsthatmatter.langbraid.server.retention.ServerRetention;

/**
 * Offers an application's agents and graphs to MCP hosts, over streamable HTTP. Each is a tool.
 *
 * <pre>{@code
 * McpServer server = McpServer.builder()
 *         .agent(support, "Answers questions about orders")
 *         .authenticator(Authenticator.bearer(tokens::userFor))
 *         .store(postgresStore)
 *         .bind("0.0.0.0", 8081)
 *         .start();
 * }</pre>
 *
 * <p>A call returns when the run has finished, waits for a decision, or has run for
 * {@link Builder#maxWait}. Unless it has finished, the host gets the run's ID, and goes on with
 * the tool {@code continue_run}. The tool {@code cancel_run} stops a run; a host that disconnects
 * or cancels its request doesn't.
 *
 * <p>The rules are those of {@code LangbraidServer}: every request is authenticated, and by
 * default only the user who started a run can see it or go on with it. To anyone else, it doesn't
 * exist. A call with the field {@code uk.appsthatmatter.langbraid/idempotency-key} in its
 * {@code _meta} starts one run, however often the user sends it.
 *
 * <p>Hosts can't decide on calls that wait for approval unless {@link Builder#acceptDecisions}
 * allows it, because the host's model could then approve them.
 */
public final class McpServer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final McpEndpoint endpoint;
    private final ServedRuns runs;

    private McpServer(HttpServer server, ExecutorService executor, McpEndpoint endpoint,
            ServedRuns runs) {
        this.server = server;
        this.executor = executor;
        this.endpoint = endpoint;
        this.runs = runs;
    }

    /** Offers one agent. Go on with the builder's other settings, and {@link Builder#start}. */
    public static Builder of(Agent<?> agent) {
        return builder().agent(agent);
    }

    /** Offers one graph. Go on with the builder's other settings, and {@link Builder#start}. */
    public static Builder of(Graph<?> graph) {
        return builder().graph(graph);
    }

    /** Offers any number of agents and graphs. */
    public static Builder builder() {
        return new Builder();
    }

    /** The address to give to hosts, such as {@code http://127.0.0.1:8081/mcp}. */
    public URI uri() {
        InetSocketAddress address = server.getAddress();
        return URI.create("http://" + McpEndpoint.literal(address.getAddress()) + ":"
                + address.getPort() + McpEndpoint.PATH);
    }

    /**
     * Deletes old runs, with what the server keeps about them. The application decides when:
     * nothing is deleted by itself.
     */
    public ServerRetention retention() {
        return runs.retention();
    }

    /**
     * Stops accepting requests and ends the ones that are waiting. Runs that are running stop
     * with the process. A host can go on with them through a new server on the same store.
     */
    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
        endpoint.close();
    }

    public static final class Builder {

        private final Map<String, Offer> offers = new LinkedHashMap<>();
        private final Set<String> hosts = new LinkedHashSet<>();
        private final Set<String> origins = new LinkedHashSet<>();
        private Authenticator authenticator;
        private RunAccess access = RunAccess.OWNER_ONLY;
        private RunContext context = RunContext.NONE;
        private RunStore store;
        private boolean acceptsDecisions;
        private String host = "127.0.0.1";
        private int port = 8081;
        private int maxRunning = 100;
        private Duration maxWait = Duration.ofSeconds(50);

        private Builder() {}

        /** Offers an agent under its name. Describe it if hosts should know when to use it. */
        public Builder agent(Agent<?> agent) {
            return add(Offer.agent(agent, null));
        }

        /**
         * Offers an agent under its name. Its input is a string.
         *
         * @param description what the agent does, for the host's model
         */
        public Builder agent(Agent<?> agent, String description) {
            return add(Offer.agent(agent, Objects.requireNonNull(description, "description")));
        }

        /** Offers a graph under its name. Describe it if hosts should know when to use it. */
        public Builder graph(Graph<?> graph) {
            return add(Offer.graph(graph, null));
        }

        /**
         * Offers a graph under its name. Its input is its state.
         *
         * @param description what the graph does, for the host's model
         */
        public Builder graph(Graph<?> graph, String description) {
            return add(Offer.graph(graph, Objects.requireNonNull(description, "description")));
        }

        /**
         * Says who makes each request. Required unless the server is bound to the local machine.
         * There, without one, every request is made by the user {@code "local"}.
         */
        public Builder authenticator(Authenticator value) {
            this.authenticator = Objects.requireNonNull(value, "authenticator");
            return this;
        }

        /** Decides what each user may do. By default, only a run's owner may use it. */
        public Builder access(RunAccess value) {
            this.access = Objects.requireNonNull(value, "access");
            return this;
        }

        /**
         * Lets hosts decide on calls that wait for approval, for the users that
         * {@link RunAccess#canDecide} allows. Off unless set.
         *
         * <p><b>The host's model can then approve calls by itself.</b> The server can't tell
         * whether a person was asked. The decision is recorded as made by the authenticated user
         * either way. Turn this on only if every host that has credentials asks its user before
         * it calls {@code continue_run}, or if approval by a model is good enough.
         */
        public Builder acceptDecisions() {
            this.acceptsDecisions = true;
            return this;
        }

        /**
         * Runs each run segment in a context taken from the request that started it, such as
         * the host's trace.
         */
        public Builder runContext(RunContext value) {
            this.context = Objects.requireNonNull(value, "runContext");
            return this;
        }

        /**
         * Where the server keeps who started each run, and idempotency keys. Use a durable
         * store, such as the one the agents use, so that hosts can go on with their runs after a
         * restart. In memory by default.
         */
        public Builder store(RunStore value) {
            this.store = Objects.requireNonNull(value, "store");
            return this;
        }

        /** How many run segments may run at once. Further calls fail. 100 unless set. */
        public Builder maxRunningRuns(int value) {
            if (value < 1) {
                throw new IllegalArgumentException("At least one run must be allowed");
            }
            maxRunning = value;
            return this;
        }

        /**
         * How long a call waits for a run. After that, the host gets the run's ID, and the run
         * goes on. Keep it shorter than the time hosts wait for an answer, which is often a
         * minute. 50 seconds unless set.
         */
        public Builder maxWait(Duration value) {
            if (value.isNegative()) {
                throw new IllegalArgumentException("The wait can't be negative");
            }
            maxWait = value;
            return this;
        }

        /** The address to listen on. {@code 127.0.0.1:8081} by default; port 0 picks one. */
        public Builder bind(String host, int port) {
            this.host = Objects.requireNonNull(host, "host");
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("No port " + port);
            }
            this.port = port;
            return this;
        }

        /**
         * The host names, without ports, that requests may be sent to, such as the name of a
         * proxy in front of this server. A server bound to the local machine only answers to
         * that machine's names unless this is set. Any other answers to every name.
         */
        public Builder allowedHosts(String... names) {
            for (String name : names) {
                hosts.add(name.toLowerCase(Locale.ROOT));
            }
            return this;
        }

        /**
         * The web origins that requests may come from, such as {@code https://app.example.com}.
         * None unless set. Requests without an Origin header, from programs other than browsers,
         * are not affected.
         */
        public Builder allowedOrigins(String... values) {
            origins.addAll(List.of(values));
            return this;
        }

        /**
         * Starts listening.
         *
         * @throws IllegalStateException if there is nothing to offer, or no authenticator and
         *     the address is not the local machine's
         */
        public McpServer start() {
            if (offers.isEmpty()) {
                throw new IllegalStateException("Add an agent or graph to offer");
            }
            InetSocketAddress address = new InetSocketAddress(address(host), port);
            boolean local = address.getAddress().isLoopbackAddress();
            if (authenticator == null && (!local || !hosts.isEmpty())) {
                throw new IllegalStateException("A server that others can reach needs an"
                        + " authenticator; without one it can only be bound to the local machine"
                        + " and answer to its names, for development");
            }
            List<Offer> offered = List.copyOf(offers.values());
            ServedRuns runs = new ServedRuns(offered, access, context,
                    store == null ? new InMemoryRunStore() : store, maxRunning, maxWait);
            String version = McpServer.class.getPackage().getImplementationVersion();
            McpEndpoint endpoint = new McpEndpoint(
                    new RunTools(offered, runs, acceptsDecisions),
                    authenticator == null ? request -> "local" : authenticator,
                    local && hosts.isEmpty() ? McpEndpoint.localHosts(address.getAddress()) : hosts,
                    origins, version == null ? "dev" : version);
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                HttpServer server = HttpServer.create(address, 0);
                server.setExecutor(executor);
                server.createContext("/", endpoint::handle);
                server.start();
                return new McpServer(server, executor, endpoint, runs);
            } catch (IOException e) {
                executor.shutdownNow();
                throw new UncheckedIOException(e);
            }
        }

        private Builder add(Offer offer) {
            if (RunTools.RESERVED.contains(offer.name())) {
                throw new IllegalArgumentException(offer.name() + " is a tool of the server");
            }
            if (offers.putIfAbsent(offer.name(), offer) != null) {
                throw new IllegalArgumentException(
                        "Two agents or graphs are called " + offer.name());
            }
            return this;
        }

        private static InetAddress address(String host) {
            try {
                return InetAddress.getByName(host);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("Unknown host " + host, e);
            }
        }
    }
}
