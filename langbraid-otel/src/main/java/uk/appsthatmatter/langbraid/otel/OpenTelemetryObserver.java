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
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.observe.RunObservation;
import uk.appsthatmatter.langbraid.core.observe.RunObserver;
import uk.appsthatmatter.langbraid.core.observe.Segment;
import uk.appsthatmatter.langbraid.core.observe.TraceRef;

/**
 * Reports agent runs to OpenTelemetry as traces and metrics. Pass the application's configured
 * {@link OpenTelemetry}, so that its exporters and collectors receive the data.
 *
 * <pre>{@code
 * Agent<String> agent = Agent.builder("writer")
 *         .model(model)
 *         .observer(OpenTelemetryObserver.create(openTelemetry))
 *         .build();
 * }</pre>
 *
 * <p>Each run segment is a span, with a child span for each model and tool call. An agent called
 * as a tool is a child of that tool's span. A run that resumes after a pause starts a new trace
 * that links to the earlier one, so no span stays open while a run waits. Span and attribute
 * names follow the OpenTelemetry GenAI conventions, which are still changing, and may change with
 * them.
 *
 * <p>Prompts, tool arguments and results are not recorded unless {@link #withContent()} is used.
 * Metrics never have run IDs or input as attributes.
 */
public final class OpenTelemetryObserver implements RunObserver {

    private static final String SCOPE = "uk.appsthatmatter.langbraid";

    private final OpenTelemetry openTelemetry;
    private final Tracer tracer;
    private final Instruments instruments;
    private final boolean content;

    private OpenTelemetryObserver(OpenTelemetry openTelemetry, boolean content) {
        this.openTelemetry = openTelemetry;
        this.tracer = openTelemetry.getTracer(SCOPE);
        this.instruments = new Instruments(openTelemetry.getMeter(SCOPE));
        this.content = content;
    }

    public static OpenTelemetryObserver create(OpenTelemetry openTelemetry) {
        return new OpenTelemetryObserver(Objects.requireNonNull(openTelemetry, "openTelemetry"),
                false);
    }

    /**
     * Also records instructions, messages, tool arguments and tool results on spans. They may
     * contain personal or secret data.
     */
    public OpenTelemetryObserver withContent() {
        return new OpenTelemetryObserver(openTelemetry, true);
    }

    @Override
    public RunObservation segmentStarted(Segment segment) {
        SpanBuilder builder = tracer.spanBuilder("invoke_agent " + segment.agentName())
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute(Names.OPERATION, "invoke_agent")
                .setAttribute(Names.AGENT_NAME, segment.agentName())
                .setAttribute(Names.RUN_ID, segment.runId().value())
                .setAttribute(Names.RESUMED, segment.isResumed());
        if (segment.parent() instanceof ToolCallSpan parent) {
            builder.setParent(Context.current().with(parent.span()));
        } else if (segment.isResumed() && !Span.current().getSpanContext().isRemote()) {
            // A resumed run starts a new trace, unless another process, such as a client
            // that sent a decision, made its own trace current.
            builder.setNoParent();
        }
        for (TraceRef earlier : segment.earlier()) {
            builder.addLink(SpanContext.createFromRemoteParent(earlier.traceId(),
                    earlier.spanId(), TraceFlags.getSampled(), TraceState.getDefault()));
        }
        return new RunSpan(builder.startSpan(), segment.agentName(), tracer, instruments, content);
    }
}
