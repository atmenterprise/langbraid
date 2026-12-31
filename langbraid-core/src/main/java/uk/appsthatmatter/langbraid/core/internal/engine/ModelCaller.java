// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.List;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.model.ToolAddition;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Calls the model through the interceptors, streams its output and retries failures. */
final class ModelCaller {

    /** Characters per token, to estimate a request's input before sending it. */
    private static final int CHARACTERS_PER_TOKEN = 4;

    private final AgentDefinition<?> agent;
    private final RunScope run;

    ModelCaller(AgentDefinition<?> agent, RunScope run) {
        this.agent = agent;
        this.run = run;
    }

    /**
     * The model's response, and what it cost.
     *
     * @param cost null if there is no price for the model that answered
     */
    record Answer(ChatResponse response, JournalEvent.ModelCost cost) {}

    Answer call(ChatRequest request, CallScope call, ModelOutput output)
            throws ModelException, InterruptedException {
        ModelCallObservation observed = run.observation()
                .modelCallStarted(call.callId(), agent.model().info(), request);
        output.onFirstOutput(observed::firstOutput);
        try {
            Answer answer = attempt(request, call, output, observed);
            observed.ended(answer.response(), null);
            return answer;
        } catch (ModelException | InterruptedException | RuntimeException | Error e) {
            observed.ended(null, e);
            throw e;
        }
    }

    private Answer attempt(
            ChatRequest request, CallScope call, ModelOutput output,
            ModelCallObservation observed)
            throws ModelException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            Sent sent = new Sent(call, observed);
            try {
                ModelInterceptor.Next chain = intercepted(request, call, output, sent);
                ChatResponse response =
                        Interruptible.run(run.cancellation(), () -> chain.proceed(request));
                return new Answer(response, sent.cost);
            } catch (ModelException e) {
                run.control().checkStopped();
                observed.attemptFailed(e);
                run.journal().append(new JournalEvent.ModelAttemptFailed(
                        call.callId(), String.valueOf(e.getMessage())));
                output.discard();
                if (!e.retryable() || attempt >= agent.retryPolicy().maxAttempts()) {
                    throw e;
                }
                waitAfter(attempt, e);
            }
        }
    }

    private ModelInterceptor.Next intercepted(
            ChatRequest original, CallScope call, ModelOutput output, Sent sent) {
        ModelInterceptor.Next next = request -> send(original, request, output, sent);
        for (ModelInterceptor interceptor : agent.modelInterceptors().reversed()) {
            ModelInterceptor.Next inner = next;
            next = request -> interceptor.intercept(request, call, inner);
        }
        return next;
    }

    private ChatResponse send(
            ChatRequest original, ChatRequest request, ModelOutput output, Sent sent)
            throws ModelException {
        // An interceptor may be calling the model again after rejecting its first answer.
        output.discard();
        sent.request = request.equals(original) ? null : request;
        sent.estimatedInput = estimateInputTokens(request);
        sent.maxOutput = request.maxOutputTokens();
        try {
            if (agent.model() instanceof FallbackModel fallback) {
                sent.attempting(fallback.models().getFirst(), true);
                return sent.answered(fallback.chat(request, output, sent));
            }
            sent.attempting(agent.model(), true);
            return sent.answered(agent.model().chat(request, output));
        } finally {
            sent.release();
        }
    }

    /** What was sent in one attempt, to which model, and what was reserved for it. */
    private final class Sent implements FallbackModel.Listener {

        private final CallScope call;
        private final ModelCallObservation observed;
        private ChatRequest request;
        private long estimatedInput;
        private long maxOutput;
        private ModelInfo model;
        private long reserved;
        private JournalEvent.ModelCost cost;

        Sent(CallScope call, ModelCallObservation observed) {
            this.call = call;
            this.observed = observed;
        }

        @Override
        public void attempting(ChatModel next) {
            attempting(next, false);
        }

        void attempting(ChatModel next, boolean first) {
            if (!first) {
                release();
            }
            run.control().countModelCall();
            model = next.info();
            reserved = run.control().reserveCost(model, estimatedInput, maxOutput);
            run.journal().append(new JournalEvent.ModelAttemptStarted(call.callId(), request));
        }

        @Override
        public void switching(ChatModel from, ChatModel to, ModelException reason) {
            String message = String.valueOf(reason.getMessage());
            observed.attemptFailed(reason);
            run.journal().append(List.of(
                    new JournalEvent.ModelAttemptFailed(call.callId(), message),
                    new JournalEvent.ModelFallback(call.callId(),
                            from.info().provider(), from.info().model(),
                            to.info().provider(), to.info().model(), message)));
        }

        ChatResponse answered(ChatResponse response) {
            run.control().addUsage(response.usage());
            cost = run.control().addCost(model, response.usage());
            return response;
        }

        void release() {
            run.control().releaseCost(reserved);
            reserved = 0;
        }
    }

    /** About four characters a token: enough to reserve a call's cost before it is made. */
    static long estimateInputTokens(ChatRequest request) {
        long characters = request.instructions() == null ? 0 : request.instructions().length();
        for (Message message : request.messages()) {
            for (Part part : message.parts()) {
                characters += switch (part) {
                    case Part.Text text -> text.text().length();
                    case Part.Reasoning reasoning -> reasoning.text().length();
                    case Part.ToolCall toolCall ->
                            toolCall.name().length() + toolCall.argumentsJson().length();
                    case Part.ToolResult result -> result.content().length();
                    case Part.Opaque opaque -> 0;
                };
            }
        }
        characters += characters(request.tools());
        for (ToolAddition addition : request.toolAdditions()) {
            characters += characters(addition.tools());
        }
        if (request.outputSchemaJson() != null) {
            characters += request.outputSchemaJson().length();
        }
        return (characters + CHARACTERS_PER_TOKEN - 1) / CHARACTERS_PER_TOKEN;
    }

    private static long characters(List<ToolSpec> tools) {
        long characters = 0;
        for (ToolSpec tool : tools) {
            characters += tool.name().length() + tool.description().length()
                    + tool.inputSchemaJson().length();
        }
        return characters;
    }

    /** Waits as long as the retry policy says, or longer if the provider asked for that. */
    private void waitAfter(int attempt, ModelException failure) throws InterruptedException {
        Duration policy = agent.retryPolicy().delayAfter(attempt);
        Duration delay = failure.retryAfter()
                .filter(asked -> asked.compareTo(policy) > 0)
                .orElse(policy);
        Interruptible.run(run.cancellation(), () -> {
            Thread.sleep(delay);
            return null;
        });
    }
}
