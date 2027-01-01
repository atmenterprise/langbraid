// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.Graph;
import uk.appsthatmatter.langbraid.core.content.ContentStore;
import uk.appsthatmatter.langbraid.core.journal.InMemoryRunStore;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.server.access.Authenticator;
import uk.appsthatmatter.langbraid.server.access.Request;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunContext;
import uk.appsthatmatter.langbraid.server.internal.http.HttpApi;
import uk.appsthatmatter.langbraid.server.internal.run.Runs;
import uk.appsthatmatter.langbraid.server.internal.run.ServerLog;
import uk.appsthatmatter.langbraid.server.internal.run.Target;
import uk.appsthatmatter.langbraid.server.retention.ServerRetention;

/**
 * Serves an application's agents and graphs over HTTP, as {@code spec/server.openapi.json}
 * describes. Clients start runs, stream their events, decide on calls that wait for approval,
 * and read run records. Runs of an agent can be turns of a conversation.
 *
 * <pre>{@code
 * LangbraidServer server = LangbraidServer.builder()
 *         .graph(orders)
 *         .agent(support)
 *         .authenticator(Authenticator.bearer(tokens::userFor))
 *         .store(postgresStore)
 *         .bind("0.0.0.0", 8080)
 *         .start();
 * }</pre>
 *
 * <p>A run belongs to this server process while a segment of it runs. Disconnecting does not
 * cancel a run. If the process stops, a client can stream what the run did, and resume it.
 * Run one server process per store: two would not know which runs the other is running.
 */
public final class LangbraidServer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final Runs runs;

    private LangbraidServer(HttpServer server, ExecutorService executor, Runs runs) {
        this.server = server;
        this.executor = executor;
        this.runs = runs;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Where the server listens, such as {@code http://127.0.0.1:8080}. */
    public URI uri() {
        InetSocketAddress address = server.getAddress();
        String host = address.getAddress().getHostAddress();
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":"
                + address.getPort());
    }

    /**
     * Deletes old runs and conversations, with what the server keeps about them. The application
     * decides when: nothing is deleted by itself.
     */
    public ServerRetention retention() {
        return runs.retention();
    }

    /**
     * Stops accepting requests and closes open streams. Runs that are running stop with the
     * process, and a client can resume them from a new server.
     */
    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    public static final class Builder {

        private final Map<String, Target> targets = new LinkedHashMap<>();
        private final List<ContentStore> contents = new ArrayList<>();
        private Authenticator authenticator;
        private RunAccess access = RunAccess.OWNER_ONLY;
        private RunContext context = RunContext.NONE;
        private RunStore store;
        private String host = "127.0.0.1";
        private int port = 8080;
        private int maxRunning = 100;

        private Builder() {}

        /** Serves an agent under its name. Its input is a string. */
        public Builder agent(Agent<?> agent) {
            return add(new Target.AgentTarget(agent));
        }

        /** Serves a graph under its name. Its input is its state. */
        public Builder graph(Graph<?> graph) {
            return add(graphTarget(graph));
        }

        /**
         * Says who makes each request, and for which tenant. Required unless the server is bound to the local
         * machine. There, without one, a request that names the local machine in its Host
         * header is made by the user {@code "local"}, and any other is refused.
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
         * Runs each run segment in a context taken from the request that started it, such as
         * the client's trace.
         */
        public Builder runContext(RunContext value) {
            this.context = Objects.requireNonNull(value, "runContext");
            return this;
        }

        /**
         * Where the server keeps who started each run, idempotency keys and events. Use a
         * durable store, such as the one the agents use, so that clients can reconnect and
         * retry after a restart. In memory by default.
         */
        public Builder store(RunStore value) {
            this.store = Objects.requireNonNull(value, "store");
            return this;
        }

        /**
         * Another content store that runs may have saved large results in, so that deleting a
         * conversation or an old run deletes them too. The server knows the stores of the agents
         * it serves and of those they call. Name those of agents that are no longer served, or that
         * the application wrapped in a tool of its own. Can be called more than once.
         */
        public Builder contentStore(ContentStore value) {
            contents.add(Objects.requireNonNull(value, "contentStore"));
            return this;
        }

        /**
         * How many run segments may run at once. Requests that would start another get 429.
         * 100 unless set.
         */
        public Builder maxRunningRuns(int value) {
            if (value < 1) {
                throw new IllegalArgumentException("At least one run must be allowed");
            }
            maxRunning = value;
            return this;
        }

        /** The address to listen on. {@code 127.0.0.1:8080} by default; port 0 picks one. */
        public Builder bind(String host, int port) {
            this.host = Objects.requireNonNull(host, "host");
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("No port " + port);
            }
            this.port = port;
            return this;
        }

        /**
         * Starts listening.
         *
         * @throws IllegalStateException if there is nothing to serve, or no authenticator and
         *     the address is not the local machine's
         */
        public LangbraidServer start() {
            if (targets.isEmpty()) {
                throw new IllegalStateException("Add an agent or graph to serve");
            }
            InetSocketAddress address = new InetSocketAddress(address(host), port);
            Authenticator users = authenticator;
            if (users == null) {
                if (!address.getAddress().isLoopbackAddress()) {
                    throw new IllegalStateException("A server bound to " + host
                            + " needs an authenticator; without one it can only be bound to"
                            + " the local machine, for development");
                }
                users = Builder::localUser;
            }
            ServerLog log = new ServerLog(store == null ? new InMemoryRunStore() : store);
            Runs runs = new Runs(
                    targets, access, context, log, maxRunning, contents);
            HttpApi api = new HttpApi(runs, users);
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                HttpServer server = HttpServer.create(address, 0);
                server.setExecutor(executor);
                server.createContext("/", api::handle);
                server.start();
                return new LangbraidServer(server, executor, runs);
            } catch (IOException e) {
                executor.shutdownNow();
                throw new UncheckedIOException(e);
            }
        }

        private Builder add(Target target) {
            if (targets.putIfAbsent(target.name(), target) != null) {
                throw new IllegalArgumentException(
                        "Two agents or graphs are called " + target.name());
            }
            return this;
        }

        /**
         * Without an authenticator, requests are the local user's, but only if they name the
         * local machine. A web page can make a browser send requests to a name it controls that
         * resolves to 127.0.0.1; their Host header gives them away.
         */
        private static String localUser(Request request) {
            String host = request.header("Host");
            if (host == null) {
                return null;
            }
            String name = host.startsWith("[")
                    ? host.substring(0, host.indexOf(']') + 1)
                    : host.replaceFirst(":\\d+$", "");
            return switch (name.toLowerCase(java.util.Locale.ROOT)) {
                case "localhost", "127.0.0.1", "[::1]" -> "local";
                default -> null;
            };
        }

        private static <S extends Record> Target graphTarget(Graph<S> graph) {
            return new Target.GraphTarget<>(graph);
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
