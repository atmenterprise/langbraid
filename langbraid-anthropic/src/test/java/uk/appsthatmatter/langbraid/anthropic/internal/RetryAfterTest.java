// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** How the wait that a provider asks for is read. */
class RetryAfterTest {

    private static final Instant NOW = Instant.parse("2026-10-21T07:28:00Z");

    @Test
    void readsSeconds() {
        assertEquals(Duration.ofSeconds(20), retryAfter("20"));
        assertEquals(Duration.ofMillis(1500), retryAfter("1.5"));
        assertEquals(Duration.ZERO, retryAfter("0"));
    }

    @Test
    void readsAnHttpDate() {
        assertEquals(Duration.ofSeconds(90), retryAfter("Wed, 21 Oct 2026 07:29:30 GMT"));
        assertEquals(Duration.ZERO, retryAfter("Wed, 21 Oct 2026 07:00:00 GMT"));
    }

    @Test
    void prefersMilliseconds() {
        assertEquals(Duration.ofMillis(250), wait(Map.of(
                "retry-after-ms", List.of("250"), "retry-after", List.of("1"))));
        assertEquals(Duration.ofSeconds(1), wait(Map.of(
                "retry-after-ms", List.of("soon"), "retry-after", List.of("1"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "soon", "-5", "NaN", "Infinity", "1e999999999",
            "99999999999999999999", "Wed, 99 Oct 2026 07:29:30 GMT"})
    void ignoresWhatItCannotRead(String value) {
        assertNull(retryAfter(value));
    }

    @Test
    void findsNothingWithoutTheHeaders() {
        assertNull(wait(Map.of()));
    }

    private static Duration retryAfter(String value) {
        return wait(Map.of("retry-after", List.of(value)));
    }

    private static Duration wait(Map<String, List<String>> headers) {
        return RetryAfter.in(name -> headers.getOrDefault(name, List.of()), NOW);
    }
}
