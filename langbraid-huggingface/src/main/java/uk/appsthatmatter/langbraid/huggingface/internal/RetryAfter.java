// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface.internal;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.List;
import java.util.Locale;

/** Reads the {@code Retry-After} header, which holds a number of seconds or an HTTP date. */
final class RetryAfter {

    private RetryAfter() {}

    /** Returns null if the header is missing or malformed. A past date gives a negative time. */
    static Duration of(HttpHeaders headers, Instant now) {
        return headers.firstValue("Retry-After").map(value -> parse(value.strip(), now))
                .orElse(null);
    }

    private static Duration parse(String value, Instant now) {
        if (value.matches("[0-9]+")) {
            try {
                return Duration.ofSeconds(Long.parseLong(value));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        for (DateTimeFormatter format : dateFormats(now)) {
            try {
                return Duration.between(now, format.parse(value, Instant::from));
            } catch (DateTimeParseException e) {
                // Try the next form.
            }
        }
        return null;
    }

    /** The usual form of an HTTP date, and the two old ones that must still be accepted. */
    private static List<DateTimeFormatter> dateFormats(Instant now) {
        // A two-digit year is never more than 50 years ahead.
        LocalDate earliestYear = LocalDate.ofInstant(now, ZoneOffset.UTC).minusYears(49);
        DateTimeFormatter rfc850 = new DateTimeFormatterBuilder()
                .appendPattern("EEEE, dd-MMM-")
                .appendValueReduced(ChronoField.YEAR, 2, 2, earliestYear)
                .appendPattern(" HH:mm:ss 'GMT'")
                .toFormatter(Locale.ENGLISH).withZone(ZoneOffset.UTC);
        DateTimeFormatter asctime = DateTimeFormatter
                .ofPattern("EEE MMM ppd HH:mm:ss yyyy", Locale.ENGLISH).withZone(ZoneOffset.UTC);
        return List.of(DateTimeFormatter.RFC_1123_DATE_TIME, rfc850, asctime);
    }
}
