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
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;
import uk.appsthatmatter.langbraid.core.observe.ModelCallObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.ToolCallObservation;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;
import uk.appsthatmatter.langbraid.core.run.Usage;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;

/** One run segment's span, and the parent of its model and tool calls. */
final class RunSpan implements RunObservation {

    private final Span span;
    private final String agentName;
    private final Tracer tracer;
    private final Instruments instruments;
    private final boolean content;
    private final long startedNanos = System.nanoTime();

    RunSpan(Span span, String agentName, Tracer tracer, Instruments instruments, boolean content) {
        this.span = span;
        this.agentName = agentName;
        this.tracer = tracer;
        this.instruments = instruments;
        this.content = content;
    }

    @Override
    public TraceRef trace() {
        SpanContext context = span.getSpanContext();
        return context.isValid() ? new TraceRef(context.getTraceId(), context.getSpanId()) : null;
    }

    @Override
    public ModelCallObservation modelCallStarted(
            String callId, ModelInfo model, ChatRequest request) {
        Span call = tracer.spanBuilder("chat " + model.model())
                .setParent(Context.current().with(span))
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute(Names.OPERATION, "chat")
                .setAttribute(Names.PROVIDER, model.provider())
                .setAttribute(Names.REQUEST_MODEL, model.model())
                .setAttribute(Names.MAX_TOKENS, (long) request.maxOutputTokens())
                .setAttribute(Names.CALL_ID, callId)
                .startSpan();
        if (content) {
            call.setAttribute(Names.INSTRUCTIONS, request.instructions());
        }
        return new ModelCallSpan(call, model, instruments);
    }

    @Override
    public ToolCallObservation toolCallStarted(
            String callId, Part.ToolCall call, ToolEffect effect) {
        Span tool = tracer.spanBuilder("execute_tool " + call.name())
                .setParent(Context.current().with(span))
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute(Names.OPERATION, "execute_tool")
                .setAttribute(Names.TOOL_NAME, call.name())
                .setAttribute(Names.TOOL_CALL_ID, call.id())
                .setAttribute(Names.TOOL_EFFECT, Names.lowerCase(effect))
                .setAttribute(Names.CALL_ID, callId)
                .startSpan();
        if (content) {
            tool.setAttribute(Names.TOOL_ARGUMENTS, call.argumentsJson());
        }
        return new ToolCallSpan(tool, call.name(), instruments, content);
    }

    @Override
    public void segmentEnded(RunStatus status, Usage usage, Throwable failure) {
        String outcome = Names.lowerCase(status);
        span.setAttribute(Names.STATUS, outcome);
        span.setAttribute(Names.INPUT_TOKENS, usage.inputTokens());
        span.setAttribute(Names.OUTPUT_TOKENS, usage.outputTokens());
        if (failure != null) {
            span.setStatus(StatusCode.ERROR, String.valueOf(failure.getMessage()));
            span.setAttribute(Names.ERROR_TYPE, Names.errorType(failure));
        }
        span.end();
        instruments.runDuration.record(seconds(startedNanos), Attributes.of(
                Names.AGENT_NAME, agentName, Names.STATUS, outcome));
    }

    static double seconds(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1e9;
    }
}
