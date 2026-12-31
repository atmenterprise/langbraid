// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Reads how long a provider asked to wait before the next attempt. */
final class RetryAfter {

    /** Limited in length, so that the number always fits a {@code Duration}. */
    private static final Pattern NUMBER = Pattern.compile("\\d{1,12}(\\.\\d{1,12})?");

    private RetryAfter() {}

    /**
     * Prefers {@code retry-after-ms}, which is more precise, to {@code retry-after}, which holds
     * seconds or an HTTP date. A date that has passed means no wait.
     *
     * @param headers the values of a header, by its name in any case
     * @return null if neither header is there, or neither can be read
     */
    static Duration in(Function<String, List<String>> headers, Instant now) {
        for (String value : headers.apply("retry-after-ms")) {
            Duration wait = number(value, 1);
            if (wait != null) {
                return wait;
            }
        }
        for (String value : headers.apply("retry-after")) {
            Duration wait = number(value, 1000);
            if (wait == null) {
                wait = until(value, now);
            }
            if (wait != null) {
                return wait;
            }
        }
        return null;
    }

    private static Duration number(String value, long millisEach) {
        String number = value.strip();
        if (!NUMBER.matcher(number).matches()) {
            return null;
        }
        return Duration.ofMillis(
                new BigDecimal(number).multiply(BigDecimal.valueOf(millisEach)).longValue());
    }

    private static Duration until(String value, Instant now) {
        try {
            Instant date = ZonedDateTime
                    .parse(value.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return date.isAfter(now) ? Duration.between(now, date) : Duration.ZERO;
        } catch (DateTimeException e) {
            return null;
        }
    }
}
