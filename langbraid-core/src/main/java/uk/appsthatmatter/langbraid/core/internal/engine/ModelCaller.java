// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.time.Duration;
import uk.appsthatmatter.langbraid.core.interceptor.ModelInterceptor;
import uk.appsthatmatter.langbraid.core.internal.journal.JournalEvent;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;

/** Calls the model through the interceptors, streams its output and retries failures. */
final class ModelCaller {

    private final AgentDefinition<?> agent;
    private final RunScope run;

    ModelCaller(AgentDefinition<?> agent, RunScope run) {
        this.agent = agent;
        this.run = run;
    }

    ChatResponse call(ChatRequest request, CallScope call, ModelOutput output)
            throws ModelException, InterruptedException {
        ModelCallObservation observed = run.observation()
                .modelCallStarted(call.callId(), agent.model().info(), request);
        output.onFirstOutput(observed::firstOutput);
        try {
            ChatResponse response = attempt(request, call, output, observed);
            observed.ended(response, null);
            return response;
        } catch (ModelException | InterruptedException | RuntimeException | Error e) {
            observed.ended(null, e);
            throw e;
        }
    }

    private ChatResponse attempt(
            ChatRequest request, CallScope call, ModelOutput output,
            ModelCallObservation observed)
            throws ModelException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                ModelInterceptor.Next chain = intercepted(request, call, output);
                return Interruptible.run(run.cancellation(), () -> chain.proceed(request));
            } catch (ModelException e) {
                run.control().checkStopped();
                observed.attemptFailed(e);
                run.journal().append(new JournalEvent.ModelAttemptFailed(
                        call.callId(), String.valueOf(e.getMessage())));
                output.discard();
                if (!e.retryable() || attempt >= agent.retryPolicy().maxAttempts()) {
                    throw e;
                }
                waitAfter(attempt);
            }
        }
    }

    private ModelInterceptor.Next intercepted(
            ChatRequest original, CallScope call, ModelOutput output) {
        ModelInterceptor.Next next = request -> send(original, request, call, output);
        for (ModelInterceptor interceptor : agent.modelInterceptors().reversed()) {
            ModelInterceptor.Next inner = next;
            next = request -> interceptor.intercept(request, call, inner);
        }
        return next;
    }

    private ChatResponse send(
            ChatRequest original, ChatRequest request, CallScope call, ModelOutput output)
            throws ModelException {
        run.control().countModelCall();
        // An interceptor may be calling the model again after rejecting its first answer.
        output.discard();
        ChatRequest changed = request.equals(original) ? null : request;
        run.journal().append(new JournalEvent.ModelAttemptStarted(call.callId(), changed));
        ChatResponse response = agent.model().chat(request, output);
        run.control().addUsage(response.usage());
        return response;
    }

    private void waitAfter(int attempt) throws InterruptedException {
        Duration delay = agent.retryPolicy().delayAfter(attempt);
        Interruptible.run(run.cancellation(), () -> {
            Thread.sleep(delay);
            return null;
        });
    }
}
