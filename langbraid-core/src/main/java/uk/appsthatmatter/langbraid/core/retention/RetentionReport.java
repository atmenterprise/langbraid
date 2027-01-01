// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.retention;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * What {@link Retention} deleted, or would have in a dry run. Two processes that delete at once can
 * both count the same run.
 *
 * @param runs how many runs, including those of conversations and those that other runs started
 * @param conversations how many conversations
 * @param kept how many finished runs and conversations were looked at and kept, by reason
 */
public record RetentionReport(long runs, long conversations, Map<KeptReason, Long> kept) {

    /** Nothing was deleted or looked at. */
    public static final RetentionReport NONE = new RetentionReport(0, 0, Map.of());

    public RetentionReport {
        Map<KeptReason, Long> copy = new EnumMap<>(KeptReason.class);
        copy.putAll(kept);
        kept = Collections.unmodifiableMap(copy);
    }

    /** Adds the counts of another report. */
    public RetentionReport plus(RetentionReport other) {
        Map<KeptReason, Long> sum = new EnumMap<>(KeptReason.class);
        sum.putAll(kept);
        other.kept.forEach((reason, count) -> sum.merge(reason, count, Long::sum));
        return new RetentionReport(
                runs + other.runs, conversations + other.conversations, sum);
    }
}
