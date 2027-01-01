// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.interceptor.ToolInterceptor;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.internal.schema.SchemaValidator;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.tool.FatalToolException;
import uk.appsthatmatter.langbraid.core.tool.OutcomeUnknownException;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/** Runs the tools that a model asked for, each on its own virtual thread. */
final class ToolRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRunner.class);

    private final AgentDefinition<?> agent;
    private final RunScope run;
    private final List<String> toolNames;
    private final Map<String, List<PendingDecision>> waiting = new ConcurrentHashMap<>();
    /** The arguments of side-effect calls that may have taken effect, by call ID. */
    private final Map<String, String> unknownOutcomes = new ConcurrentHashMap<>();
    /** Why nobody knows whether they did, by call ID. */
    private final Map<String, Exception> unknownReasons = new ConcurrentHashMap<>();
    /** The calls whose tool this runner has started. */
    private final Set<String> started = ConcurrentHashMap.newKeySet();

    ToolRunner(AgentDefinition<?> agent, RunScope run, List<String> toolNames) {
        this.agent = agent;
        this.run = run;
        this.toolNames = List.copyOf(toolNames);
    }

    /**
     * The calls whose nested runs paused for a decision, by call ID, with what they wait for.
     * Their outputs are null.
     */
    Map<String, List<PendingDecision>> waiting() {
        return waiting;
    }

    /**
     * The side-effect calls that timed out or lost their answer, so that nobody knows whether
     * they took effect, by call ID, with the arguments they started with. Their outputs are
     * null, and a person must decide what happens to them.
     */
    Map<String, String> unknownOutcomes() {
        return unknownOutcomes;
    }

    /**
     * Returns the outputs in the order of the requests, with null for a call that is waiting for
     * a decision.
     *
     * <p>If the run is stopped, running tools are interrupted but not waited for. The journal
     * then shows that they started and not how they ended.
     */
    List<ToolOutput> run(List<ToolRequest> requests) throws InterruptedException {
        List<ToolOutput> outputs = new ArrayList<>();
        if (agent.sequentialTools()) {
            for (ToolRequest request : requests) {
                run.control().checkStopped();
                outputs.add(await(start(request)));
            }
            return outputs;
        }
        List<FutureTask<ToolOutput>> tasks = requests.stream().map(this::start).toList();
        RuntimeException failure = null;
        for (FutureTask<ToolOutput> task : tasks) {
            try {
                outputs.add(await(task));
            } catch (RuntimeException e) {
                run.control().checkStopped();
                // Let the other tools finish, so that the journal has their results.
                failure = failure == null ? e : failure;
            }
        }
        if (failure != null) {
            throw failure;
        }
        return outputs;
    }

    private FutureTask<ToolOutput> start(ToolRequest request) {
        FutureTask<ToolOutput> task = new FutureTask<>(() -> execute(request));
        Thread.ofVirtual().name("langbraid-tool-" + request.call().name()).start(task);
        return task;
    }

    private ToolOutput await(FutureTask<ToolOutput> task) throws InterruptedException {
        return Interruptible.run(run.cancellation(), () -> {
            try {
                return task.get();
            } catch (ExecutionException e) {
                switch (e.getCause()) {
                    case RuntimeException cause -> throw cause;
                    case Error cause -> throw cause;
                    default -> throw new IllegalStateException(e.getCause());
                }
            }
        });
    }

    private ToolOutput execute(ToolRequest request) {
        String callId = request.scope().callId();
        ToolCallObservation observed = run.observation()
                .toolCallStarted(callId, request.call(), request.effect());
        run.toolCallObserved(callId, observed);
        ToolOutput output = null;
        Throwable failure = null;
        ToolCallObservation.Scope current = observed.makeCurrent();
        try {
            output = request.tool() == null
                    ? ToolOutput.error(
                            agent.prompts().unknownTool(request.call().name(), toolNames))
                    : callTool(request);
            if (unknownOutcomes.containsKey(callId)) {
                // Whatever an interceptor made of it, only a person can say what happened.
                output = null;
                failure = unknownReasons.get(callId);
                run.control().checkStopped();
                return null;
            }
        } catch (NestedRunWaiting e) {
            // The call isn't finished: it continues when the run resumes.
            waiting.put(callId, e.pending());
            return null;
        } catch (FatalToolException e) {
            failure = e;
            finish(request, ToolOutput.error(String.valueOf(e.getMessage())));
            throw e;
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            current.close();
            // A call that waits ends this segment's span without an output.
            observed.ended(output, failure);
            run.toolCallEnded(callId);
        }
        return finish(request, output);
    }

    private ToolOutput callTool(ToolRequest request) {
        try {
            checkArguments(request, request.call());
            ToolInterceptor.Next chain = intercepted(request);
            ToolOutput output = Interruptible.run(
                    run.cancellation(), () -> chain.proceed(request.call()));
            return Objects.requireNonNull(output, "the tool returned nothing");
        } catch (InvalidJsonException e) {
            return ToolOutput.error(agent.prompts().invalidArguments(e.getMessage()));
        } catch (FatalToolException | RunStopped | NestedRunWaiting e) {
            throw e;
        } catch (Exception e) {
            // An interrupted tool usually throws, which is not a failure of the tool.
            run.control().checkStopped();
            if (e instanceof ToolTimedOut) {
                return ToolOutput.error(agent.prompts().toolTimedOut(
                        request.call().name(), guard(request).policy().timeout()));
            }
            return ToolOutput.error(agent.prompts().toolFailed(request.call().name(), e));
        }
    }

    private ToolInterceptor.Next intercepted(ToolRequest request) {
        ToolInterceptor.Next next = call -> invoke(request, call);
        for (ToolInterceptor interceptor : agent.toolInterceptors().reversed()) {
            ToolInterceptor.Next inner = next;
            next = call -> interceptor.intercept(call, request.scope(), inner);
        }
        return next;
    }

    private ToolOutput invoke(ToolRequest request, Part.ToolCall call) throws Exception {
        if (!call.argumentsJson().equals(request.call().argumentsJson())) {
            checkArguments(request, call);
        }
        ToolGuard guard = guard(request);
        CallScope scope = request.scope();
        if (unknownOutcomes.containsKey(scope.callId())) {
            // An interceptor is trying again, but the first try may have taken effect.
            throw unknownReasons.get(scope.callId());
        }
        ToolOutput cached =
                request.startedBefore() ? null : guard.cached(call.argumentsJson(), scope);
        if (cached != null) {
            started(request, call);
            return cached;
        }
        ToolGuard.Start start = guard.start(request.startedBefore());
        if (start == null) {
            return refused(request);
        }
        try {
            started(request, call);
        } catch (RuntimeException | Error e) {
            start.undecided();
            start.ended();
            throw e;
        }
        try {
            ToolOutput output = guard.policy().timeout() == null
                    ? callHere(request, call, start)
                    : callInTime(request, call, start, guard.policy().timeout());
            guard.keep(call.argumentsJson(), scope, output);
            if (output == null) {
                start.failed();
            } else {
                start.succeeded();
            }
            return output;
        } catch (Exception | Error e) {
            if (saysNothingAboutTheTool(e)) {
                start.undecided();
            } else {
                start.failed();
            }
            if (e instanceof OutcomeUnknownException unknown
                    && request.effect() == ToolEffect.SIDE_EFFECT) {
                outcomeUnknown(scope.callId(), call, unknown);
            }
            throw e;
        }
    }

    private void outcomeUnknown(String callId, Part.ToolCall call, Exception reason) {
        unknownReasons.put(callId, reason);
        unknownOutcomes.put(callId, call.argumentsJson());
    }

    private ToolGuard guard(ToolRequest request) {
        return agent.toolGuards().of(request.call().name());
    }

    private void started(ToolRequest request, Part.ToolCall call) {
        CallScope scope = request.scope();
        run.journal().append(new JournalEvent.ToolStarted(
                scope.callId(), call.argumentsJson(), scope.idempotencyKey()));
        started.add(scope.callId());
        run.events().toolStarted(
                scope.callId(), request.modelCallId(), request.call().name());
    }

    /** The call isn't started, so the journal must not say that it was. */
    private ToolOutput refused(ToolRequest request) {
        if (started.contains(request.scope().callId())) {
            // An interceptor tried again. The model must not be told that the tool never ran.
            throw new IllegalStateException("it keeps failing, so it was not tried again");
        }
        return ToolOutput.error(agent.prompts().toolUnavailable(request.call().name()));
    }

    /** Whether a call ended for a reason other than its tool failing. */
    private boolean saysNothingAboutTheTool(Throwable failure) {
        return failure instanceof InvalidJsonException
                || failure instanceof NestedRunWaiting
                || run.control().isStopped();
    }

    private static ToolOutput callHere(
            ToolRequest request, Part.ToolCall call, ToolGuard.Start start) throws Exception {
        try {
            return request.tool().call(call.argumentsJson(), request.scope());
        } finally {
            start.ended();
        }
    }

    /**
     * Runs the tool on another thread, so that this one can go on without it. A tool that ran out
     * of time is interrupted but not waited for, and what it returns later is dropped.
     */
    private ToolOutput callInTime(
            ToolRequest request, Part.ToolCall call, ToolGuard.Start start, Duration timeout)
            throws Exception {
        String callId = request.scope().callId();
        Cancellation stop = new Cancellation();
        CallScope scope = request.scope().stoppedBy(stop);
        ToolCallObservation observed = run.toolObservation(callId);
        FutureTask<ToolOutput> task = new FutureTask<>(() -> {
            ToolCallObservation.Scope current = observed.makeCurrent();
            try {
                return request.tool().call(call.argumentsJson(), scope);
            } finally {
                current.close();
            }
        });
        Cancellation.Registration stopsWithRun = run.cancellation().onCancel(stop::cancel);
        Thread.ofVirtual().name("langbraid-timed-tool-" + request.call().name()).start(() -> {
            try {
                task.run();
            } finally {
                stopsWithRun.close();
                start.ended();
            }
        });
        try {
            return result(task, timeout);
        } catch (TimeoutException e) {
            if (!task.cancel(true)) {
                // It finished just in time, or threw this exception itself.
                return result(task, timeout);
            }
            cancel(stop);
            run.control().checkStopped();
            ToolTimedOut timedOut = new ToolTimedOut(request.call().name(), timeout);
            if (request.effect() == ToolEffect.SIDE_EFFECT) {
                outcomeUnknown(callId, call, timedOut);
            }
            throw timedOut;
        } catch (InterruptedException e) {
            task.cancel(true);
            cancel(stop);
            throw e;
        }
    }

    private static ToolOutput result(FutureTask<ToolOutput> task, Duration timeout)
            throws Exception {
        try {
            return task.get(Nanos.of(timeout), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case Exception cause -> throw cause;
                case Error cause -> throw cause;
                default -> throw new IllegalStateException(e.getCause());
            }
        }
    }

    /** On another thread, because what the tool does to stop may be slow or fail. */
    private static void cancel(Cancellation stop) {
        Thread.ofVirtual().name("langbraid-tool-stop").start(() -> {
            try {
                stop.cancel();
            } catch (RuntimeException e) {
                LOG.warn("A tool that timed out failed to stop. The run continues.", e);
            }
        });
    }

    private static void checkArguments(ToolRequest request, Part.ToolCall call) {
        SchemaValidator.validate(
                Json.parse(request.tool().spec().inputSchemaJson()),
                Json.parse(call.argumentsJson()));
    }

    /** Records the result, and returns what the model gets of it. */
    private ToolOutput finish(ToolRequest request, ToolOutput output) {
        String callId = request.scope().callId();
        JournalEvent.ToolFinished finished = run.results().finished(request, output);
        List<JournalEvent> events = new ArrayList<>();
        events.add(finished);
        events.add(run.skills().finished(callId, output));
        events.add(run.chosenTools().finished(callId, output));
        events.removeIf(Objects::isNull);
        run.journal().append(events);
        run.events().toolFinished(callId, request.modelCallId(), request.call().name(),
                output.error() ? RunEvent.ToolStatus.FAILED : RunEvent.ToolStatus.SUCCEEDED);
        return finished.output();
    }
}
