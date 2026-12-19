// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The prices of the models an agent uses, in one currency. Run records show each model call's
 * cost and the price it was calculated with, and a cost limit needs a price for every model the
 * agent may call.
 *
 * <pre>{@code
 * Prices prices = Prices.builder("USD")
 *         .price("anthropic", "claude-sonnet-5-5", Price.perMillionTokens("3", "15"))
 *         .build();
 * }</pre>
 */
public final class Prices {

    private static final Prices NONE = new Prices(null, Map.of());

    private final String currency;
    private final Map<String, Price> prices;

    private Prices(String currency, Map<String, Price> prices) {
        this.currency = currency;
        this.prices = Map.copyOf(prices);
    }

    /** No prices, so costs are not counted. */
    public static Prices none() {
        return NONE;
    }

    /** @param currency a code such as {@code USD}, shown with every cost */
    public static Builder builder(String currency) {
        return new Builder(currency);
    }

    /** The currency code, or null if there are no prices. */
    public String currency() {
        return currency;
    }

    public boolean isEmpty() {
        return prices.isEmpty();
    }

    /** The price of a model, matched by its provider and model name. */
    public Optional<Price> find(ModelInfo model) {
        return Optional.ofNullable(prices.get(key(model.provider(), model.model())));
    }

    private static String key(String provider, String model) {
        return provider + "\n" + model;
    }

    public static final class Builder {

        private final String currency;
        private final Map<String, Price> prices = new HashMap<>();

        private Builder(String currency) {
            Objects.requireNonNull(currency, "currency");
            if (currency.isBlank()) {
                throw new IllegalArgumentException("The currency must not be blank");
            }
            this.currency = currency;
        }

        /** Sets the price of a model, by the names its {@link ChatModel#info()} gives. */
        public Builder price(String provider, String model, Price price) {
            Objects.requireNonNull(provider, "provider");
            Objects.requireNonNull(model, "model");
            prices.put(key(provider, model), Objects.requireNonNull(price, "price"));
            return this;
        }

        public Prices build() {
            return new Prices(currency, prices);
        }
    }
}
