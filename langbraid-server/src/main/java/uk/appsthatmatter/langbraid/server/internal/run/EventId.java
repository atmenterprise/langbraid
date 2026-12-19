// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal.run;

import uk.appsthatmatter.langbraid.server.internal.ApiException;

/**
 * Where an event is in a run's stream. A kept event has ID {@code "17"}. A text or reasoning
 * delta is not kept, and gets an ID such as {@code "17.3"}: the third since event 17. Once its
 * message completes, a kept {@code text} or {@code reasoning} event holds the whole text.
 */
public record EventId(long kept, int delta) implements Comparable<EventId> {

    static final EventId START = new EventId(0, 0);

    /** @throws ApiException if it is not an event ID */
    public static EventId parse(String value) {
        if (value == null || value.isBlank()) {
            return START;
        }
        try {
            int dot = value.indexOf('.');
            EventId id = dot < 0
                    ? new EventId(Long.parseLong(value.trim()), 0)
                    : new EventId(Long.parseLong(value.substring(0, dot).trim()),
                            Integer.parseInt(value.substring(dot + 1).trim()));
            if (id.kept < 0 || id.delta < 0) {
                throw new NumberFormatException(value);
            }
            return id;
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("Not an event ID: " + value);
        }
    }

    @Override
    public int compareTo(EventId other) {
        int byKept = Long.compare(kept, other.kept);
        return byKept != 0 ? byKept : Integer.compare(delta, other.delta);
    }

    @Override
    public String toString() {
        return delta == 0 ? Long.toString(kept) : kept + "." + delta;
    }
}
