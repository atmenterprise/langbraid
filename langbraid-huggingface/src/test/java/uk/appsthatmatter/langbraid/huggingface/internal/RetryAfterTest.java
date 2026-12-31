// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RetryAfterTest {

    private static final Instant NOW = Instant.parse("1994-11-06T08:49:07Z");

    @Test
    void readsSeconds() {
        assertEquals(Duration.ofSeconds(120), read(" 120 "));
        assertEquals(Duration.ZERO, read("0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT",
        "Sun Nov  6 08:49:37 1994"})
    void readsEveryFormOfHttpDate(String date) {
        assertEquals(Duration.ofSeconds(30), read(date));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "soon", "-5", "1.5", "99999999999999999999",
        "Sun, 99 Nov 1994 08:49:37 GMT"})
    void ignoresAMalformedValue(String value) {
        assertNull(read(value));
    }

    @Test
    void isNullWithoutTheHeader() {
        assertNull(RetryAfter.of(HttpHeaders.of(Map.of(), (name, value) -> true), NOW));
    }

    private static Duration read(String value) {
        return RetryAfter.of(HttpHeaders.of(Map.of("retry-after", List.of(value)),
                (name, each) -> true), NOW);
    }
}
