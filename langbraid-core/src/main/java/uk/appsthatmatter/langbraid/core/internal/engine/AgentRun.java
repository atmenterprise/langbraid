package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.internal.json.InvalidJsonException;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.StopReason;
import uk.appsthatmatter.langbraid.core.run.AgentException;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.InvalidOutputException;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/**
 * One run of an agent: call the model, run the tools it asks for, and repeat until it answers.
 */
public final class AgentRun<T> {

    private final AgentDefinition<T> agent;
    private final RunScope run;
    private final ModelCaller modelCaller;
    private final Conversation conversation = new Conversation();

    private AgentRun(AgentDefinition<T> agent, RunScope run) {
        this.agent = agent;
        this.run = run;
        this.modelCaller = new ModelCaller(agent, run);
    }

    /** Runs the agent on the current thread. */
    public static <T> RunResult<T> start(
            AgentDefinition<T> agent,
            String input,
            Consumer<RunEvent> onEvent,
            Cancellation cancellation) {
        try (RunControl control = RunControl.root(agent.limits(), cancellation)) {
            RunScope run = RunScope.root(
                    agent.name(), control, agent.store(), new EventSink(onEvent));
            return new AgentRun<>(agent, run).execute(input);
        }
    }

    /** Runs the agent as part of another run's tool call. */
    static <T> RunResult<T> startNested(
            AgentDefinition<T> agent, String input, CallScope caller) {
        try (RunControl control = caller.run().control().child(agent.limits())) {
            RunScope run = RunScope.nested(agent.name(), control, caller);
            caller.run().journal().append(
                    new JournalEvent.AgentCalled(caller.callId(), run.runId().value()));
            return new AgentRun<>(agent, run).execute(input);
        }
    }

    private RunResult<T> execute(String input) {
        try {
            Toolbox tools = new Toolbox(agent, run);
            begin(tools, Message.user(input));
            T output = converse(tools);
            finish(RunStatus.COMPLETED, Json.write(output), null, null);
            return new RunResult.Completed<>(run.runId(), output, run.control().usage());
        } catch (InterruptedException e) {
            if (!run.control().isStopped()) {
                // Something other than LangBraid interrupted this thread, so leave it marked.
                Thread.currentThread().interrupt();
                run.control().cancel();
            }
            return stopped();
        } catch (ModelException | RuntimeException e) {
            if (run.control().isStopped()) {
                return stopped();
            }
            throw failed(e);
        } catch (Error e) {
            recordFailure(e);
            run.control().cancel();
            throw e;
        }
    }

    private void begin(Toolbox tools, Message input) {
        CallScope caller = run.caller();
        String outputSchema = agent.output().requestSchemaJson();
        run.journal().append(new JournalEvent.RunStarted(
                agent.name(),
                Fingerprint.of(agent.instructions(), tools.specs(), outputSchema),
                caller == null ? null : caller.runId().value(),
                caller == null ? null : caller.callId(),
                agent.instructions(),
                tools.specs(),
                outputSchema,
                agent.maxOutputTokens(),
                input));
        run.events().runStarted(agent.name());
        conversation.add(input);
    }

    private T converse(Toolbox tools) throws ModelException, InterruptedException {
        List<String> causes = List.of();
        int repairs = 0;
        while (true) {
            run.control().checkStopped();
            run.control().checkTokens();
            CallScope call = run.newCall();
            ModelOutput stream =
                    new ModelOutput(run.events(), call.callId(), agent.holdText());
            Message message = callModel(call, causes, tools, stream);
            int position = conversation.add(message);
            Optional<String> answer = answerIn(message);
            if (answer.isEmpty()) {
                stream.complete(message, position);
                causes = runTools(call, message.toolCalls(), tools);
                continue;
            }
            try {
                T output = agent.output().read(answer.get());
                stream.complete(message, position);
                return output;
            } catch (InvalidJsonException e) {
                stream.discard();
                if (repairs++ >= agent.maxOutputRepairs()) {
                    throw new InvalidOutputException(run.runId(),
                            "The answer is not valid: " + e.getMessage(), answer.get());
                }
                addMessage(repairRequest(message, e.getMessage()));
                causes = List.of(call.callId());
            }
        }
    }

    private Message callModel(
            CallScope call, List<String> causes, Toolbox tools, ModelOutput stream)
            throws ModelException, InterruptedException {
        ModelInfo model = agent.model().info();
        run.journal().append(new JournalEvent.ModelCallStarted(
                call.callId(), causes, model.provider(), model.model(), conversation.size()));
        ChatRequest request = new ChatRequest(
                agent.instructions(),
                conversation.messages(),
                tools.specs(),
                agent.output().requestSchemaJson(),
                agent.maxOutputTokens());
        ChatResponse response = modelCaller.call(request, call, stream);
        run.journal().append(new JournalEvent.ModelCallFinished(call.callId(), response));
        if (response.stopReason() != StopReason.COMPLETE
                && response.stopReason() != StopReason.TOOL_CALLS) {
            // The run fails below, so nothing streamed for this call is final.
            stream.discard();
        }
        switch (response.stopReason()) {
            case COMPLETE, TOOL_CALLS -> {
                return response.message();
            }
            // The response may be incomplete, so its tool calls must not run.
            case MAX_TOKENS -> throw new AgentException(run.runId(),
                    "The model reached its output limit of " + agent.maxOutputTokens()
                            + " tokens before it finished", null);
            case REFUSED -> throw new AgentException(
                    run.runId(), "The model refused to answer", null);
            default -> throw new AgentException(
                    run.runId(), "The model stopped for an unknown reason", null);
        }
    }

    /** Returns the model's answer, or nothing if it wants to use tools first. */
    private Optional<String> answerIn(Message message) {
        List<Part.ToolCall> calls = message.toolCalls();
        if (calls.isEmpty()) {
            return Optional.of(message.text());
        }
        if (calls.size() == 1 && submitsOutput(calls.getFirst())) {
            return Optional.of(calls.getFirst().argumentsJson());
        }
        return Optional.empty();
    }

    private boolean submitsOutput(Part.ToolCall call) {
        return agent.output().needsTool() && call.name().equals(agent.prompts().outputToolName());
    }

    private Message repairRequest(Message answer, String problem) {
        List<Part.ToolCall> calls = answer.toolCalls();
        if (calls.isEmpty()) {
            return Message.user(agent.output().needsTool()
                    ? agent.prompts().outputToolNotCalled()
                    : agent.prompts().invalidOutput(problem));
        }
        ToolOutput rejection = ToolOutput.error(agent.prompts().invalidOutput(problem));
        return new Message(Message.Role.TOOL, List.of(toolResult(calls.getFirst(), rejection)));
    }

    /** Runs the tools, adds their results in one message and returns the calls' IDs. */
    private List<String> runTools(CallScope modelCall, List<Part.ToolCall> calls, Toolbox tools)
            throws InterruptedException {
        List<ToolRequest> requests = new ArrayList<>();
        for (Part.ToolCall call : calls) {
            if (!submitsOutput(call)) {
                requests.add(request(modelCall, call, tools));
            }
        }
        Iterator<ToolOutput> outputs =
                new ToolRunner(agent, run, tools.names()).run(requests).iterator();
        List<Part> results = new ArrayList<>();
        for (Part.ToolCall call : calls) {
            results.add(toolResult(call, submitsOutput(call)
                    ? ToolOutput.error(agent.prompts().outputToolNotAlone())
                    : outputs.next()));
        }
        addMessage(new Message(Message.Role.TOOL, results));
        return requests.isEmpty()
                ? List.of(modelCall.callId())
                : requests.stream().map(request -> request.scope().callId()).toList();
    }

    private ToolRequest request(CallScope modelCall, Part.ToolCall call, Toolbox tools) {
        CallScope scope = run.newCall();
        run.journal().append(new JournalEvent.ToolRequested(
                scope.callId(), modelCall.callId(), call, tools.effectOf(call.name())));
        return new ToolRequest(scope, modelCall.callId(), call, tools.find(call.name()));
    }

    private static Part.ToolResult toolResult(Part.ToolCall call, ToolOutput output) {
        return new Part.ToolResult(call.id(), call.name(), output.content(), output.error());
    }

    private void addMessage(Message message) {
        run.journal().append(new JournalEvent.MessageAdded(message));
        conversation.add(message);
    }

    private RunResult<T> stopped() {
        Stop stop = run.control().reason();
        Usage usage = run.control().usage();
        if (stop.isCancellation()) {
            finish(RunStatus.CANCELLED, null, null, null);
            return new RunResult.Cancelled<>(run.runId(), usage);
        }
        finish(RunStatus.LIMIT_REACHED, null, null,
                new JournalEvent.LimitUse(stop.limit(), stop.allowed(), stop.used()));
        return new RunResult.LimitReached<>(run.runId(), stop.limit(), usage);
    }

    private AgentException failed(Exception cause) {
        recordFailure(cause);
        return cause instanceof AgentException e && e.run().equals(run.runId())
                ? e
                : new AgentException(run.runId(), "The run failed: " + cause.getMessage(), cause);
    }

    /** Keeps the original failure even if it can't be recorded. */
    private void recordFailure(Throwable cause) {
        try {
            finish(RunStatus.FAILED, null, String.valueOf(cause.getMessage()), null);
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
    }

    private void finish(
            RunStatus status, String outputJson, String error, JournalEvent.LimitUse limit) {
        if (!run.journal().isStarted()) {
            return;
        }
        run.journal().append(new JournalEvent.RunFinished(
                status, outputJson, error, limit, run.control().usage()));
        run.events().runFinished(status);
    }
}
