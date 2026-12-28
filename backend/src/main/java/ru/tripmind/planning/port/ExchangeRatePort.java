package ru.tripmind.planning.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Objects;
import java.util.Optional;

@FunctionalInterface
public interface ExchangeRatePort {
    /** Если курса нет, не возвращать 0/1 как замену. Дата ответа может отличаться от запрошенной. */
    Optional<Rate> find(Currency from, Currency to, LocalDate requestedDate);

    record Rate(Currency from, Currency to, LocalDate effectiveDate, BigDecimal multiplier) {
        public Rate {
            Objects.requireNonNull(from);
            Objects.requireNonNull(to);
            Objects.requireNonNull(effectiveDate);
            Objects.requireNonNull(multiplier);
            if (multiplier.signum() <= 0) throw new IllegalArgumentException("Курс должен быть положительным.");
        }
    }
}
