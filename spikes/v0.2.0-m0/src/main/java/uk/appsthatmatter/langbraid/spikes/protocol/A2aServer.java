// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.spikes.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AErrorResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2ARequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SubscribeToTaskRequest;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.User;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.util.sse.SseFormatter;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.InternalError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.a2aproject.sdk.transport.jsonrpc.handler.JSONRPCHandler;
import uk.appsthatmatter.langbraid.spikes.protocol.OrderGraph.Order;

/**
 * The same runs served over A2A 1.0 (JSON-RPC binding) with the official Java SDK, on the JDK's
 * HTTP server instead of Quarkus.
 *
 * <p>Mapping: a run is a task. LangBraid events travel as status updates whose message holds the
 * event as a data part; text deltas travel as artifact chunks. A pause is the input-required
 * state with the pending decisions as a data part. Decisions are a follow-up message on the same
 * task, with the decisions as a data part.
 */
final class A2aServer implements AutoCloseable {

    private final Runs runs;
    private final HttpServer server;
    private final JSONRPCHandler handler;
    private final MainEventBusProcessor processor;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    A2aServer(Runs runs) throws IOException {
        this.runs = runs;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";

        InMemoryTaskStore tasks = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        InMemoryQueueManager queues = new InMemoryQueueManager(tasks, bus);
        processor = new MainEventBusProcessor(bus, tasks, PushNotificationSender.NOOP, queues);
        processor.start();
        DefaultRequestHandler requests = DefaultRequestHandler.builder()
                .agentExecutor(new RunExecutor())
                .taskStore(tasks)
                .queueManager(queues)
                .mainEventBusProcessor(processor)
                .executor(executor)
                .eventConsumerExecutor(executor)
                .authorizationProvider(new Owners())
                .build();
        AgentCard card = AgentCard.builder()
                .name("order")
                .description("Drafts an order and sends it after approval.")
                .version("0.0.0")
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("application/json"))
                .defaultOutputModes(List.of("application/json", "text/plain"))
                .skills(List.of(AgentSkill.builder().id("order").name("order")
                        .description("Order something").tags(List.of("order")).build()))
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url)))
                .build();
        handler = new JSONRPCHandler(card, requests, executor);

        server.setExecutor(executor);
        server.createContext("/.well-known/agent-card.json", this::card);
        server.createContext("/a2a", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void card(HttpExchange exchange) throws IOException {
        try (exchange) {
            write(exchange, 200, JsonUtil.toJson(handler.getAgentCard()));
        } catch (Exception e) {
            write(exchange, 500, "{}");
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || !header.startsWith("Bearer ")) {
                write(exchange, 401, "{}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            ServerCallContext context = new ServerCallContext(new Named(header.substring(7)),
                    new HashMap<>(), Set.of(),
                    exchange.getRequestHeaders().getFirst("A2A-Version"));
            A2ARequest<?> request = null;
            try {
                request = JSONRPCUtils.parseRequestBody(body, null);
                if (request instanceof SendStreamingMessageRequest req) {
                    handler.authorizeTaskAccess(req.getParams().message().taskId(), context,
                            TaskOperation.MESSAGE_SEND_STREAM);
                    stream(exchange, handler.onMessageSendStream(req, context));
                } else if (request instanceof SubscribeToTaskRequest req) {
                    handler.authorizeTaskAccess(req.getParams().id(), context,
                            TaskOperation.SUBSCRIBE_TO_TASK);
                    stream(exchange, handler.onSubscribeToTask(req, context));
                } else if (request instanceof GetTaskRequest req) {
                    write(exchange, 200, serialize(handler.onGetTask(req, context)));
                } else if (request instanceof SendMessageRequest req) {
                    write(exchange, 200, serialize(handler.onMessageSend(req, context)));
                } else if (request instanceof CancelTaskRequest req) {
                    write(exchange, 200, serialize(handler.onCancelTask(req, context)));
                } else {
                    write(exchange, 200, serialize(new A2AErrorResponse(request.getId(),
                            new UnsupportedOperationError())));
                }
            } catch (A2AError e) {
                write(exchange, 200, serialize(request == null
                        ? new A2AErrorResponse(e)
                        : new A2AErrorResponse(request.getId(), e)));
            } catch (Exception e) {
                write(exchange, 200, serialize(new A2AErrorResponse(
                        new InternalError(String.valueOf(e.getMessage())))));
            }
        }
    }

    private static void stream(HttpExchange exchange,
            Flow.Publisher<SendStreamingMessageResponse> publisher) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        CountDownLatch done = new CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;
            private long id;

            @Override
            public void onSubscribe(Flow.Subscription value) {
                subscription = value;
                value.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(SendStreamingMessageResponse item) {
                try {
                    out.write(SseFormatter.formatResponseAsSSE(item, id++)
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException e) {
                    // The client went away.
                    subscription.cancel();
                    done.countDown();
                }
            }

            @Override
            public void onError(Throwable error) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String serialize(A2AResponse<?> response) {
        if (response.getError() != null) {
            return JSONRPCUtils.toJsonRPCErrorResponse(response.getId(), response.getError());
        }
        com.google.protobuf.MessageOrBuilder proto = switch (response) {
            case GetTaskResponse r -> ProtoUtils.ToProto.task(r.getResult());
            case CancelTaskResponse r -> ProtoUtils.ToProto.task(r.getResult());
            case SendMessageResponse r -> ProtoUtils.ToProto.taskOrMessage(r.getResult());
            default -> throw new IllegalArgumentException(response.getClass().getName());
        };
        return JSONRPCUtils.toJsonRPCResultResponse(response.getId(), proto);
    }

    private static void write(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    /** Runs LangBraid runs as A2A tasks. */
    private final class RunExecutor implements AgentExecutor {

        private final Map<String, Runs.Run> taskRuns = new ConcurrentHashMap<>();
        private final Map<String, Long> sent = new ConcurrentHashMap<>();

        @Override
        public void execute(RequestContext context, AgentEmitter emitter) throws A2AError {
            String user = context.getCallContext().getUser().getUsername();
            Message message = context.getMessage();
            JsonNode data = data(message);
            Runs.Run run;
            if (context.getTask() == null) {
                // The message ID is the only idempotency key A2A offers.
                run = runs.start(user, message.messageId(),
                        Runs.JSON.convertValue(data.path("input"), Order.class));
                taskRuns.put(context.getTaskId(), run);
                emitter.submit();
            } else {
                run = taskRuns.get(context.getTaskId());
                List<Runs.DecisionRequest> requests = new ArrayList<>();
                for (JsonNode d : data.path("decisions")) {
                    requests.add(new Runs.DecisionRequest(d.path("callId").asText(),
                            d.path("outcome").asText(),
                            d.hasNonNull("reason") ? d.path("reason").asText() : null,
                            d.has("arguments") ? d.path("arguments").toString() : null));
                }
                try {
                    runs.decide(user, run.id(), requests);
                } catch (RuntimeException e) {
                    emitter.requiresInput(emitter.newAgentMessage(
                            List.of(new TextPart(e.getMessage())), null));
                    return;
                }
            }
            emitter.startWork();
            pump(context.getTaskId(), run, emitter);
        }

        /** Copies the run's events into the task until the run pauses or ends. */
        private void pump(String taskId, Runs.Run run, AgentEmitter emitter) {
            Set<String> texts = new HashSet<>();
            long after = sent.getOrDefault(taskId, 0L);
            try {
                while (true) {
                    List<Runs.Event> events = run.after(after, true);
                    if (events.isEmpty()) {
                        break;
                    }
                    for (Runs.Event event : events) {
                        JsonNode json = Runs.read(event.json());
                        if (event.type().equals("text_delta")) {
                            String artifact = "text-" + json.path("operationId").asText();
                            emitter.addArtifact(List.of(new TextPart(json.path("text").asText())),
                                    artifact, "draft", Map.of("langbraid.eventId", event.id()),
                                    !texts.add(artifact), false);
                        } else {
                            emitter.updateStatus(TaskState.TASK_STATE_WORKING,
                                    emitter.newAgentMessage(List.of(new DataPart(map(json))),
                                            Map.of("langbraid.event", event.type())));
                        }
                        after = event.id();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            sent.put(taskId, after);
            switch (run.status()) {
                case "awaiting_decision" -> emitter.requiresInput(emitter.newAgentMessage(
                        List.<Part<?>>of(new DataPart(Map.of("pending",
                                Runs.JSON.convertValue(Runs.read(Runs.pendingJson(run.pending())),
                                        List.class)))),
                        null));
                case "completed" -> {
                    emitter.addArtifact(List.of(new DataPart(map(Runs.read(run.outputJson())))),
                            "output", "output", null);
                    emitter.complete();
                }
                default -> emitter.fail();
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> map(JsonNode json) {
            return Runs.JSON.convertValue(json, Map.class);
        }

        private static JsonNode data(Message message) {
            for (Part<?> part : message.parts()) {
                if (part instanceof DataPart data) {
                    return Runs.JSON.valueToTree(data.data());
                }
            }
            return Runs.JSON.createObjectNode();
        }
    }

    /** The authenticated user, from the bearer token. */
    private record Named(String name) implements User {
        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public String getUsername() {
            return name;
        }
    }

    /** Only the user who created a task may read it or send to it. */
    private static final class Owners implements TaskAuthorizationProvider {
        private final Map<String, String> owners = new ConcurrentHashMap<>();

        @Override
        public boolean checkRead(ServerCallContext context, String taskId, TaskOperation op) {
            return context.getUser().getUsername().equals(owners.get(taskId));
        }

        @Override
        public boolean checkWrite(ServerCallContext context, String taskId, TaskOperation op) {
            return checkRead(context, taskId, op);
        }

        @Override
        public boolean checkCreate(ServerCallContext context, TaskOperation op) {
            return context.getUser().isAuthenticated();
        }

        @Override
        public boolean isTaskRecorded(String taskId) {
            return owners.containsKey(taskId);
        }

        @Override
        public void recordOwnership(ServerCallContext context, String taskId, TaskOperation op) {
            owners.putIfAbsent(taskId, context.getUser().getUsername());
        }
    }
}
