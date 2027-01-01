// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import java.util.List;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.FallbackModel;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;

/** Calls the model through the interceptors, streams its output and retries failures. */
final class ModelCaller {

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
     * @param attempted whether the model was asked, and not only an interceptor
     * @param changedRequest what was sent if an interceptor changed it, otherwise null
     */
    record Answer(ChatResponse response, JournalEvent.ModelCost cost, boolean attempted,
            ChatRequest changedRequest) {}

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
                return new Answer(response, sent.cost, sent.model != null, sent.request);
            } catch (ModelException e) {
                run.control().checkStopped();
                observed.attemptFailed(e);
                run.journal().append(new JournalEvent.ModelAttemptFailed(
                        call.callId(), String.valueOf(e.getMessage())));
                output.discard();
                if (!e.retryable() || attempt >= agent.retryPolicy().maxAttempts()) {
                    throw e;
                }
                waitAfter(attempt, e, sent.othersWait);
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
        sent.estimatedInput = request.estimatedInputTokens();
        sent.maxOutput = request.maxOutputTokens();
        try {
            if (agent.model() instanceof FallbackModel fallback) {
                return sent.answered(fallback.chat(request, output, sent));
            }
            sent.attempting(agent.model());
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
        /** How long until another fallback model is ready, or null. */
        private Duration othersWait;

        Sent(CallScope call, ModelCallObservation observed) {
            this.call = call;
            this.observed = observed;
        }

        @Override
        public void othersWait(Duration wait) {
            othersWait = wait;
        }

        @Override
        public void attempting(ChatModel next) {
            release();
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

    /**
     * Waits as long as the retry policy says, or longer if the provider asked for that.
     *
     * @param othersWait how long until another fallback model is ready, or null. The last attempt
     *     waits for it if there is time.
     * @throws ModelException the failure itself, if the provider asked for a wait and the run
     *     doesn't have enough time left to try again after it
     */
    private void waitAfter(int attempt, ModelException failure, Duration othersWait)
            throws ModelException, InterruptedException {
        Duration policy = agent.retryPolicy().delayAfter(attempt);
        Duration delay = failure.retryAfter()
                .filter(asked -> asked.compareTo(policy) > 0)
                .orElse(policy);
        if (failure.retryAfter().isPresent()
                && delay.compareTo(run.control().remainingTime()) >= 0) {
            throw failure;
        }
        boolean waitForOthers = othersWait != null
                && attempt + 1 == agent.retryPolicy().maxAttempts()
                && othersWait.compareTo(delay) > 0
                && othersWait.compareTo(run.control().remainingTime()) < 0;
        Interruptible.run(run.cancellation(), () -> {
            Thread.sleep(waitForOthers ? othersWait : delay);
            return null;
        });
    }
}
