package ru.tripmind.planning.live;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import ru.tripmind.planning.port.ExchangeRatePort;

/** Небольшой LRU только для подтверждённых справочных курсов. Не для цен поставщиков. */
final class ReferenceRateCache implements ExchangeRatePort {
    private final ExchangeRatePort delegate;
    private final Clock clock;
    private final Duration ttl;
    private final int capacity;
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    ReferenceRateCache(ExchangeRatePort delegate, Clock clock, Duration ttl, int capacity) {
        this.delegate = Objects.requireNonNull(delegate);
        this.clock = Objects.requireNonNull(clock);
        this.ttl = Objects.requireNonNull(ttl);
        this.capacity = capacity;
        if (ttl.isNegative() || ttl.isZero() || ttl.compareTo(Duration.ofHours(1)) > 0 || capacity < 1) {
            throw new IllegalArgumentException("Некорректный кэш справочных курсов.");
        }
    }

    @Override
    public Optional<Rate> find(Currency from, Currency to, LocalDate date) {
        var key = new Key(from, to, date);
        synchronized (entries) {
            var known = entries.get(key);
            if (known != null && clock.instant().isBefore(known.until())) return Optional.of(known.rate());
            if (known != null) entries.remove(key);
        }
        // Внешний запрос выполняется вне монитора; чужой поиск не задерживает текущий deadline.
        var fetched = delegate.find(from, to, date)
                .filter(rate -> from.equals(rate.from()) && to.equals(rate.to()) && !rate.effectiveDate().isAfter(date));
        fetched.ifPresent(rate -> {
            synchronized (entries) {
                entries.put(key, new Entry(rate, clock.instant().plus(ttl)));
                while (entries.size() > capacity) entries.remove(entries.keySet().iterator().next());
            }
        });
        return fetched;
    }

    private record Key(Currency from, Currency to, LocalDate date) {}
    private record Entry(Rate rate, Instant until) {}
}
