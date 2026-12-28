package ru.tripmind.planning.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import ru.tripmind.integration.http.ProviderFailure;
import ru.tripmind.planning.port.ExchangeRatePort;
import ru.tripmind.planning.port.ExchangeRatePort.Rate;
import ru.tripmind.planning.port.ProviderPrice;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Округляем каждую показываемую часть, только потом складываем отображаемые суммы. */
public final class BudgetPricing {
    public enum BudgetVerdict { WITHIN, OVER, UNKNOWN }

    private final ExchangeRatePort exchange;

    public BudgetPricing(ExchangeRatePort exchange) {
        this.exchange = Objects.requireNonNull(exchange);
    }

    /** Запоминает курс и отсутствие курса на время одного подтверждённого поиска. */
    public BudgetPricing forSearch() {
        var memo = new LinkedHashMap<RateKey, Optional<Rate>>();
        return new BudgetPricing((from, to, date) -> memo.computeIfAbsent(new RateKey(from, to, date),
                key -> rate(key.from(), key.to(), key.date())));
    }

    private record RateKey(Currency from, Currency to, LocalDate date) {}

    public Quote quote(Optional<ProviderPrice> roundTrip, Optional<ProviderPrice> stay,
                       Currency budgetCurrency, LocalDate requestedDate) {
        Objects.requireNonNull(roundTrip);
        Objects.requireNonNull(stay);
        Objects.requireNonNull(budgetCurrency);
        Objects.requireNonNull(requestedDate);
        var rates = new LinkedHashMap<Currency, Optional<Rate>>();
        var convertedFlight = converted(roundTrip, budgetCurrency, requestedDate, rates);
        var convertedStay = converted(stay, budgetCurrency, requestedDate, rates);
        var total = convertedFlight.flatMap(f -> convertedStay.map(s ->
                new ProviderPrice(f.amount().add(s.amount()), budgetCurrency)));
        return new Quote(roundTrip, stay, convertedFlight, convertedStay, total,
                rates.values().stream().flatMap(Optional::stream).toList());
    }

    private Optional<ProviderPrice> converted(Optional<ProviderPrice> original, Currency target,
                                               LocalDate date, Map<Currency, Optional<Rate>> rates) {
        return original.flatMap(price -> {
            if (price.currency().equals(target)) {
                return Optional.of(displayAmount(price.amount(), target));
            }
            return rates.computeIfAbsent(price.currency(), from -> rate(from, target, date))
                    .map(r -> displayAmount(price.amount().multiply(r.multiplier()), target));
        });
    }

    private Optional<Rate> rate(Currency from, Currency to, LocalDate date) {
        try {
            return exchange.find(from, to, date)
                    .filter(r -> r.from().equals(from) && r.to().equals(to) && !r.effectiveDate().isAfter(date));
        } catch (ProviderFailure unavailable) {
            // Цена непроверена, а не нулевая. Исходные суммы и доступные части сохраняются.
            return Optional.empty();
        }
    }

    private static ProviderPrice displayAmount(BigDecimal amount, Currency currency) {
        // V1 показывает две дробные цифры и сохраняет суммы в PostgreSQL numeric(..., 2).
        return new ProviderPrice(amount.setScale(2, RoundingMode.HALF_UP), currency);
    }

    public static final class Quote {
        private final Optional<ProviderPrice> originalRoundTrip;
        private final Optional<ProviderPrice> originalStay;
        private final Optional<ProviderPrice> roundTrip;
        private final Optional<ProviderPrice> stay;
        private final Optional<ProviderPrice> total;
        private final List<Rate> rates;

        private Quote(Optional<ProviderPrice> originalRoundTrip, Optional<ProviderPrice> originalStay,
                      Optional<ProviderPrice> roundTrip, Optional<ProviderPrice> stay,
                      Optional<ProviderPrice> total, List<Rate> rates) {
            this.originalRoundTrip = originalRoundTrip;
            this.originalStay = originalStay;
            this.roundTrip = roundTrip;
            this.stay = stay;
            this.total = total;
            this.rates = List.copyOf(rates);
        }

        public Optional<ProviderPrice> total() {
            return total;
        }

        public BudgetVerdict verdict(ProviderPrice budget) {
            Objects.requireNonNull(budget);
            return total.filter(t -> t.currency().equals(budget.currency()))
                    .map(t -> t.amount().compareTo(budget.amount()) <= 0
                            ? BudgetVerdict.WITHIN : BudgetVerdict.OVER)
                    .orElse(BudgetVerdict.UNKNOWN);
        }

        /** Денежная проекция по OpenAPI для существующего search_options.price_snapshot (JSONB). */
        public ObjectNode snapshot(JsonMapper mapper) {
            var node = mapper.createObjectNode().put("status", total.isPresent() ? "COMPLETE" : "PARTIAL");
            originalRoundTrip.ifPresent(value -> putMoney(node, "originalRoundTrip", value));
            originalStay.ifPresent(value -> putMoney(node, "originalStay", value));
            roundTrip.ifPresent(value -> putMoney(node, "roundTrip", value));
            stay.ifPresent(value -> putMoney(node, "stay", value));
            total.ifPresent(value -> putMoney(node, "total", value));
            var array = node.putArray("exchangeRates");
            for (Rate rate : rates) {
                array.addObject().put("from", rate.from().getCurrencyCode())
                        .put("to", rate.to().getCurrencyCode())
                        .put("rate", rate.multiplier()).put("on", rate.effectiveDate().toString());
            }
            return node;
        }

        private static void putMoney(ObjectNode node, String field, ProviderPrice value) {
            node.putObject(field).put("amount", value.amount())
                    .put("currency", value.currency().getCurrencyCode());
        }
    }
}
