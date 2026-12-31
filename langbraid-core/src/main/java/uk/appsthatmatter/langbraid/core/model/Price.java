// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import uk.appsthatmatter.langbraid.core.run.Usage;

/**
 * What a model charges, per million tokens, in the currency of the {@link Prices} it belongs to.
 * The application supplies prices: the framework doesn't know them, and they change.
 *
 * <pre>{@code
 * Price price = Price.perMillionTokens("3", "15")
 *         .withCacheReads("0.30")
 *         .withCacheWrites("3.75");
 * }</pre>
 *
 * @param cacheReadPerMillionTokens the price of input read from a cache, or null if it costs the
 *     same as other input
 * @param cacheWritePerMillionTokens the price of input written to a cache, or null if it costs
 *     the same as other input
 */
public record Price(
        BigDecimal inputPerMillionTokens,
        BigDecimal outputPerMillionTokens,
        BigDecimal cacheReadPerMillionTokens,
        BigDecimal cacheWritePerMillionTokens) {

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    public Price {
        Objects.requireNonNull(inputPerMillionTokens, "inputPerMillionTokens");
        Objects.requireNonNull(outputPerMillionTokens, "outputPerMillionTokens");
        if (inputPerMillionTokens.signum() < 0 || outputPerMillionTokens.signum() < 0
                || cacheReadPerMillionTokens != null && cacheReadPerMillionTokens.signum() < 0
                || cacheWritePerMillionTokens != null && cacheWritePerMillionTokens.signum() < 0) {
            throw new IllegalArgumentException("Prices must not be negative");
        }
    }

    /** A price without separate prices for cached input. */
    public Price(BigDecimal inputPerMillionTokens, BigDecimal outputPerMillionTokens) {
        this(inputPerMillionTokens, outputPerMillionTokens, null, null);
    }

    /** For example {@code Price.perMillionTokens("3", "15")}. */
    public static Price perMillionTokens(String input, String output) {
        return new Price(new BigDecimal(input), new BigDecimal(output));
    }

    /** The same price, with input read from a cache at this price per million tokens. */
    public Price withCacheReads(String price) {
        return new Price(inputPerMillionTokens, outputPerMillionTokens,
                new BigDecimal(price), cacheWritePerMillionTokens);
    }

    /** The same price, with input written to a cache at this price per million tokens. */
    public Price withCacheWrites(String price) {
        return new Price(inputPerMillionTokens, outputPerMillionTokens,
                cacheReadPerMillionTokens, new BigDecimal(price));
    }

    /** What some tokens cost at this price, if none of the input is cached. */
    public BigDecimal cost(long inputTokens, long outputTokens) {
        return cost(new Usage(inputTokens, outputTokens));
    }

    /** What a model call's usage cost at this price. */
    public BigDecimal cost(Usage usage) {
        long cached = usage.cacheReadInputTokens() + usage.cacheWriteInputTokens();
        long uncached = Math.max(0, usage.inputTokens() - cached);
        BigDecimal cost = times(inputPerMillionTokens, uncached)
                .add(times(orInput(cacheReadPerMillionTokens), usage.cacheReadInputTokens()))
                .add(times(orInput(cacheWritePerMillionTokens), usage.cacheWriteInputTokens()))
                .add(times(outputPerMillionTokens, usage.outputTokens()))
                .divide(MILLION, 12, RoundingMode.UP)
                .stripTrailingZeros();
        return cost.scale() < 0 ? cost.setScale(0) : cost;
    }

    /**
     * The most that a call with this many tokens can cost, however much of its input is read from
     * or written to a cache.
     */
    public BigDecimal highestCost(long inputTokens, long outputTokens) {
        BigDecimal highestInput = inputPerMillionTokens
                .max(orInput(cacheReadPerMillionTokens))
                .max(orInput(cacheWritePerMillionTokens));
        return new Price(highestInput, outputPerMillionTokens).cost(inputTokens, outputTokens);
    }

    private BigDecimal orInput(BigDecimal cachePrice) {
        return cachePrice == null ? inputPerMillionTokens : cachePrice;
    }

    private static BigDecimal times(BigDecimal price, long tokens) {
        return price.multiply(BigDecimal.valueOf(tokens));
    }
}
