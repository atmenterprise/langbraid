// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.otel;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.util.List;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;

/** One model call's span, including its retries. */
final class ModelCallSpan implements ModelCallObservation {

    private final Span span;
    private final ModelInfo model;
    private final Instruments instruments;
    private final long startedNanos = System.nanoTime();
    private int failedAttempts;

    ModelCallSpan(Span span, ModelInfo model, Instruments instruments) {
        this.span = span;
        this.model = model;
        this.instruments = instruments;
    }

    @Override
    public void firstOutput() {
        double seconds = RunSpan.seconds(startedNanos);
        span.addEvent("gen_ai.first_output");
        instruments.timeToFirstOutput.record(seconds, metricAttributes(null));
    }

    @Override
    public void attemptFailed(ModelException failure) {
        failedAttempts++;
        span.addEvent("langbraid.attempt_failed", Attributes.of(
                Names.ERROR_TYPE, Names.errorType(failure),
                AttributeKey.booleanKey("langbraid.retryable"), failure.retryable()));
    }

    @Override
    public void ended(ChatResponse response, Throwable failure) {
        span.setAttribute(Names.ATTEMPTS, failedAttempts + (failure == null ? 1L : 0L));
        String errorType = failure == null ? null : Names.errorType(failure);
        if (response != null) {
            span.setAttribute(Names.RESPONSE_MODEL, response.model());
            span.setAttribute(Names.FINISH_REASONS,
                    List.of(Names.lowerCase(response.stopReason())));
            span.setAttribute(Names.INPUT_TOKENS, response.usage().inputTokens());
            span.setAttribute(Names.OUTPUT_TOKENS, response.usage().outputTokens());
            Attributes attributes = metricAttributes(null);
            instruments.tokenUsage.record(response.usage().inputTokens(),
                    attributes.toBuilder().put(Names.TOKEN_TYPE, "input").build());
            instruments.tokenUsage.record(response.usage().outputTokens(),
                    attributes.toBuilder().put(Names.TOKEN_TYPE, "output").build());
        }
        if (failure != null) {
            span.setStatus(StatusCode.ERROR, String.valueOf(failure.getMessage()));
            span.setAttribute(Names.ERROR_TYPE, errorType);
        }
        span.end();
        instruments.operationDuration.record(
                RunSpan.seconds(startedNanos), metricAttributes(errorType));
    }

    private Attributes metricAttributes(String errorType) {
        var attributes = Attributes.builder()
                .put(Names.OPERATION, "chat")
                .put(Names.PROVIDER, model.provider())
                .put(Names.REQUEST_MODEL, model.model());
        if (errorType != null) {
            attributes.put(Names.ERROR_TYPE, errorType);
        }
        return attributes.build();
    }
}
