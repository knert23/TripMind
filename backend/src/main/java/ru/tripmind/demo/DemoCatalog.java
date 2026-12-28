package ru.tripmind.demo;

import org.springframework.stereotype.Component;
import org.springframework.core.io.ClassPathResource;
import ru.tripmind.integration.searchapi.StayMapper;
import ru.tripmind.planning.PriceBreakdown;
import ru.tripmind.planning.StayQuote;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Зафиксированный пример из searchapi-check. Здесь нет живого поиска и ключей API. */
@Component
public class DemoCatalog {

    public record Flight(String number, String from, String to,
                  LocalDateTime departure, LocalDateTime arrival) {}

    public record Option(String id, String title, Flight outbound, Flight inbound,
                  StayQuote.Stay stay, PriceBreakdown price) {}

    public record Example(LocalDate checkedOn, LocalDate checkIn, LocalDate checkOut,
                   int adults, List<Option> options) {}

    private final StayQuote economy;
    private final StayQuote daytime;
    private final StayQuote apartment;

    public DemoCatalog(StayMapper mapper, JsonMapper json) throws IOException {
        // Восстановленные по отчёту фрагменты читаем один раз при старте.
        // Если комплект примеров повреждён, об этом нужно узнать до показа.
        try (var stream = new ClassPathResource("demo/stays.json").getInputStream()) {
            var stays = json.readTree(stream);
            economy = mapper.hotel(stays.path("economy")).orElseThrow();
            daytime = mapper.hotel(stays.path("daytime")).orElseThrow();
            apartment = mapper.apartment(stays.path("apartment")).orElseThrow();
        }
    }

    public Example options() {
        var outbound = new Flight("PC 387", "VKO", "SAW",
                LocalDateTime.parse("2027-06-10T04:00"), LocalDateTime.parse("2027-06-10T08:10"));
        // Время в каждом аэропорту местное. Дата прилёта хранится отдельно,
        // иначе ночной перелёт легко принять за прилёт в день выселения.
        var late = new Flight("PC 386", "SAW", "VKO",
                LocalDateTime.parse("2027-06-17T22:40"), LocalDateTime.parse("2027-06-18T02:55"));
        var early = new Flight("PC 388", "SAW", "VKO",
                LocalDateTime.parse("2027-06-17T09:45"), LocalDateTime.parse("2027-06-17T14:00"));

        return new Example(LocalDate.of(2026, 12, 20), LocalDate.of(2027, 6, 10),
                LocalDate.of(2027, 6, 17), 2, List.of(
                option("economy", "Минимум затрат", outbound, late, economy, "771"),
                option("daytime", "Дневное возвращение", outbound, early, daytime, "807"),
                option("apartment", "Своя квартира", outbound, late, apartment, "771")
        ));
    }

    private Option option(String id, String title, Flight outbound, Flight inbound,
                          StayQuote quote, String roundTrip) {
        var price = new PriceBreakdown(new BigDecimal(roundTrip), quote.total(), "USD");
        return new Option(id, title, outbound, inbound, quote.stay(), price);
    }
}
