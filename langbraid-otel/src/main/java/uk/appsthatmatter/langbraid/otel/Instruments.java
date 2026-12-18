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

/** The metrics. Names follow the GenAI conventions where they have one. */
final class Instruments {

    final DoubleHistogram operationDuration;
    final LongHistogram tokenUsage;
    final DoubleHistogram timeToFirstOutput;
    final DoubleHistogram runDuration;
    final DoubleHistogram toolDuration;

    Instruments(Meter meter) {
        operationDuration = meter.histogramBuilder("gen_ai.client.operation.duration")
                .setUnit("s")
                .setDescription("Duration of model calls, including retries")
                .build();
        tokenUsage = meter.histogramBuilder("gen_ai.client.token.usage")
                .ofLongs()
                .setUnit("{token}")
                .setDescription("Tokens used by model calls")
                .build();
        timeToFirstOutput = meter.histogramBuilder("langbraid.model.time_to_first_output")
                .setUnit("s")
                .setDescription("Time until a model call's first streamed output")
                .build();
        runDuration = meter.histogramBuilder("langbraid.run.duration")
                .setUnit("s")
                .setDescription("Duration of run segments")
                .build();
        toolDuration = meter.histogramBuilder("langbraid.tool.duration")
                .setUnit("s")
                .setDescription("Duration of tool calls")
                .build();
    }
}
