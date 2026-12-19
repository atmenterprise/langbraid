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
 */
public record Price(BigDecimal inputPerMillionTokens, BigDecimal outputPerMillionTokens) {

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    public Price {
        Objects.requireNonNull(inputPerMillionTokens, "inputPerMillionTokens");
        Objects.requireNonNull(outputPerMillionTokens, "outputPerMillionTokens");
        if (inputPerMillionTokens.signum() < 0 || outputPerMillionTokens.signum() < 0) {
            throw new IllegalArgumentException("Prices must not be negative");
        }
    }

    /** For example {@code Price.perMillionTokens("3", "15")}. */
    public static Price perMillionTokens(String input, String output) {
        return new Price(new BigDecimal(input), new BigDecimal(output));
    }

    /** What some tokens cost at this price. */
    public BigDecimal cost(long inputTokens, long outputTokens) {
        BigDecimal cost = inputPerMillionTokens.multiply(BigDecimal.valueOf(inputTokens))
                .add(outputPerMillionTokens.multiply(BigDecimal.valueOf(outputTokens)))
                .divide(MILLION, 12, RoundingMode.UP)
                .stripTrailingZeros();
        return cost.scale() < 0 ? cost.setScale(0) : cost;
    }

    /** What a model call's usage cost at this price. */
    public BigDecimal cost(Usage usage) {
        return cost(usage.inputTokens(), usage.outputTokens());
    }
}
