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
import java.util.List;
import java.util.Locale;
import uk.appsthatmatter.langbraid.core.event.RunEvent.RunStatus;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.tool.ToolOutput;

/** One tool call's span. A nested agent's run becomes its child. */
final class ToolCallSpan implements ToolCallObservation {

    private final Span span;
    private final String toolName;
    private final Instruments instruments;
    private final boolean content;
    private final long startedNanos = System.nanoTime();

    ToolCallSpan(Span span, String toolName, Instruments instruments, boolean content) {
        this.span = span;
        this.toolName = toolName;
        this.instruments = instruments;
        this.content = content;
    }

    Span span() {
        return span;
    }

    @Override
    public Scope makeCurrent() {
        io.opentelemetry.context.Scope scope = span.makeCurrent();
        return scope::close;
    }

    @Override
    public void ended(ToolOutput output, Throwable failure) {
        // No output and no failure: the call waits for a decision in a nested run or step.
        String status = failure != null || (output != null && output.error())
                ? "failed"
                : output == null ? "awaiting_decision" : "succeeded";
        span.setAttribute(Names.STATUS, status);
        if (output != null && content) {
            span.setAttribute(Names.TOOL_RESULT, output.content());
        }
        if (failure != null) {
            span.setStatus(StatusCode.ERROR, String.valueOf(failure.getMessage()));
            span.setAttribute(Names.ERROR_TYPE, Names.errorType(failure));
        } else if (output != null && output.error()) {
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
        instruments.toolDuration.record(RunSpan.seconds(startedNanos),
                Attributes.of(Names.TOOL_NAME, toolName, Names.STATUS, status));
    }
}
