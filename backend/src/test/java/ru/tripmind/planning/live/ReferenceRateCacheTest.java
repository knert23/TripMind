package ru.tripmind.planning.live;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.port.ExchangeRatePort;
import ru.tripmind.planning.port.ProviderPrice;

import static org.junit.jupiter.api.Assertions.*;

class ReferenceRateCacheTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final Currency RUB = Currency.getInstance("RUB");
    private static final LocalDate DATE = LocalDate.of(2026, 12, 20);

    @Test
    void onlyConfirmedRatesAreReusedWithDateDirectionAndBoundedTtl() {
        var clock = new MutableClock();
        var count = new AtomicInteger();
        var cache = new ReferenceRateCache((from, to, date) -> {
            int current = count.incrementAndGet();
            return Optional.of(new ExchangeRatePort.Rate(from, to, date, BigDecimal.valueOf(current)));
        }, clock, Duration.ofMinutes(5), 2);
        var first = cache.find(USD, RUB, DATE).orElseThrow();
        assertEquals(first, cache.find(USD, RUB, DATE).orElseThrow());
        assertEquals(1, count.get());
        cache.find(RUB, USD, DATE);
        cache.find(USD, RUB, DATE.plusDays(1));
        assertEquals(3, count.get());
        // История другого дня и обратная пара не заменяют исходную запись; LRU её вытеснил.
        assertNotEquals(first, cache.find(USD, RUB, DATE).orElseThrow());
        assertEquals(4, count.get());
        clock.now = clock.now.plus(Duration.ofMinutes(5));
        cache.find(USD, RUB, DATE);
        assertEquals(5, count.get());
    }

    @Test
    void missingRateIsMemoizedOnlyWithinOneSearchAndSameCurrencyDoesNotCallProvider() {
        var outside = new AtomicInteger();
        var cached = new ReferenceRateCache((from, to, day) -> {
            outside.incrementAndGet();
            return Optional.empty();
        }, new MutableClock(), Duration.ofMinutes(5), 8);
        var pricing = new BudgetPricing(cached);
        var first = pricing.forSearch();
        var price = Optional.of(new ProviderPrice(BigDecimal.TEN, USD));
        assertTrue(first.quote(price, price, RUB, DATE).total().isEmpty());
        assertTrue(first.quote(price, price, RUB, DATE).total().isEmpty());
        assertEquals(1, outside.get());
        var refresh = pricing.forSearch();
        refresh.quote(price, price, RUB, DATE);
        assertEquals(2, outside.get());
        assertTrue(refresh.quote(price, price, USD, DATE).total().isPresent());
        assertEquals(2, outside.get());
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-20T20:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
