package ru.tripmind.planning.port;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Currency;
import java.util.List;

/** Один адаптер отвечает за один тип жилья: частичные результаты не пропадают при сбое другого. */
@FunctionalInterface
public interface StayPort {
    List<Offer> find(Query query);

    enum Type { HOTEL, APARTMENT }

    record Query(String cityId, String cityName, LocalDate checkIn, LocalDate checkOut,
                 int adults, Type type, Currency currency) {}

    // Полная цена за период и группу; null означает, что цена не подтверждена.
    record Offer(String source, String sourceId, String name, Type type,
                 LocalDate checkIn, LocalDate checkOut, BigDecimal rating, ProviderPrice stayTotal) {}
}
