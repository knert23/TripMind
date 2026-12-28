package ru.tripmind.integration.frankfurter;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import ru.tripmind.integration.http.ProviderFailure;
import ru.tripmind.integration.http.ProviderHttp;
import ru.tripmind.planning.port.ExchangeRatePort;

/** Frankfurter v2: исторический курс прямой валютной пары, без ключа. */
public final class FrankfurterExchangeRates implements ExchangeRatePort {
    private final ProviderHttp http;

    public FrankfurterExchangeRates(ProviderHttp http) {
        this.http = Objects.requireNonNull(http);
    }

    @Override
    public Optional<Rate> find(Currency from, Currency to, LocalDate requestedDate) {
        Objects.requireNonNull(from);
        Objects.requireNonNull(to);
        Objects.requireNonNull(requestedDate);
        if (from.equals(to)) {
            return Optional.of(new Rate(from, to, requestedDate, java.math.BigDecimal.ONE));
        }
        try {
            var response = http.get(List.of("rate", from.getCurrencyCode(), to.getCurrencyCode()),
                    Map.of("date", requestedDate.toString()));
            var multiplier = response.path("rate");
            if (!response.path("base").isString() || !response.path("quote").isString()
                    || !from.getCurrencyCode().equals(response.path("base").stringValue())
                    || !to.getCurrencyCode().equals(response.path("quote").stringValue())
                    || !response.path("date").isString()
                    || !multiplier.isNumber()) {
                return Optional.empty();
            }
            var date = LocalDate.parse(response.path("date").stringValue());
            var exactRate = multiplier.decimalValue();
            if (date.isAfter(requestedDate) || exactRate.signum() <= 0) {
                return Optional.empty();
            }
            return Optional.of(new Rate(from, to, date, exactRate));
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        } catch (ProviderFailure failure) {
            if (failure.status() == 404 || failure.status() == 422) {
                return Optional.empty();
            }
            throw failure;
        }
    }
}
