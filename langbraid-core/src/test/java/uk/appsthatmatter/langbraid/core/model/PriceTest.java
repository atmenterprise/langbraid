// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import uk.appsthatmatter.langbraid.core.run.Usage;

class PriceTest {

    private static final Price PLAIN = Price.perMillionTokens("3", "15");
    private static final Price CACHED = PLAIN.withCacheReads("0.30").withCacheWrites("3.75");
    /** 100 uncached, 1,000 read from and 100 written to a cache, and 300 of output. */
    private static final Usage USAGE = new Usage(1200, 300, 1000, 100);

    @Test
    void chargesEachKindOfTokenItsOwnPrice() {
        assertEquals(new BigDecimal("0.005475"), CACHED.cost(USAGE));
    }

    @Test
    void cachedTokensCostTheInputPriceWithoutCachePrices() {
        assertEquals(PLAIN.cost(1200, 300), PLAIN.cost(USAGE));
        assertEquals(new BigDecimal("0.0081"), PLAIN.cost(USAGE));
        // Only reads have a price: 200 other tokens at 3.
        assertEquals(new BigDecimal("0.0054"), PLAIN.withCacheReads("0.30").cost(USAGE));
    }

    @Test
    void cachePricesDoNotChangeUncachedCosts() {
        assertEquals(PLAIN.cost(1200, 300), CACHED.cost(1200, 300));
        assertEquals(PLAIN.cost(1200, 300), CACHED.cost(new Usage(1200, 300)));
    }

    @Test
    void neverChargesForLessThanNoUncachedTokens() {
        assertEquals(new BigDecimal("0.0003"), CACHED.cost(new Usage(10, 0, 1000, 0)));
    }

    @Test
    void theHighestCostCoversEveryUseOfTheCache() {
        assertEquals(CACHED.cost(new Usage(1000, 10, 0, 1000)), CACHED.highestCost(1000, 10));
        assertEquals(PLAIN.cost(1000, 10), PLAIN.highestCost(1000, 10));
        assertEquals(PLAIN.cost(1000, 10),
                PLAIN.withCacheReads("0.30").withCacheWrites("0").highestCost(1000, 10));
    }

    @Test
    void refusesNegativePrices() {
        assertThrows(IllegalArgumentException.class, () -> PLAIN.withCacheReads("-1"));
        assertThrows(IllegalArgumentException.class, () -> PLAIN.withCacheWrites("-1"));
    }
}
