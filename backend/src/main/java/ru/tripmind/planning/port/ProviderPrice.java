package ru.tripmind.planning.port;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Objects;

public record ProviderPrice(BigDecimal amount, Currency currency) {
    public ProviderPrice {
        Objects.requireNonNull(amount);
        Objects.requireNonNull(currency);
        if (amount.signum() < 0) throw new IllegalArgumentException("Отрицательная цена поставщика.");
    }
}
