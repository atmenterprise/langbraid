// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.observe;

import java.util.Objects;

/** Identifies the span of one run segment in a tracing system. */
public record TraceRef(String traceId, String spanId) {

    public TraceRef {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
    }
}
