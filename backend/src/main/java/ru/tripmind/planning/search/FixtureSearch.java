package ru.tripmind.planning.search;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.demo.DemoCatalog;
import ru.tripmind.persistence.SearchJob;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Component
@Profile({"dev", "test"})
class FixtureSearch {
    enum Scenario { AVAILABLE, APARTMENTS_DOWN, FAIL_ALL, NO_MORNING_REPLACEMENT }

    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");
    private static final String MOSCOW = "Europe/Moscow";
    private static final String ISTANBUL = "Europe/Istanbul";
    private final DemoCatalog catalog;
    private final JsonMapper mapper;
    private final Scenario scenario;

    FixtureSearch(DemoCatalog catalog, JsonMapper mapper,
                  @Value("${tripmind.search.fixture:AVAILABLE}") Scenario scenario) {
        this.catalog = catalog;
        this.mapper = mapper;
        this.scenario = scenario;
    }

    Result execute(SearchInput.Criteria criteria) {
        if (scenario == Scenario.FAIL_ALL) {
            return new Result(SearchJob.Status.FAILED, List.of(), null, List.of(
                    new Warning("SOURCE_UNAVAILABLE", "SEARCH", "В тестовом наборе источники недоступны.")));
        }
        var example = catalog.options();
        if (!criteria.origin().equals("RU:MOW") || !criteria.destination().equals("TR:IST")
                || !criteria.outbound().equals(example.checkIn()) || !criteria.inbound().equals(example.checkOut())
                || criteria.adults() != example.adults()) {
            return new Result(SearchJob.Status.COMPLETED, List.of(), null, List.of(
                    new Warning("FIXTURE_NOT_AVAILABLE", "SEARCH",
                            "Для указанного маршрута, дат или числа взрослых нет локального примера.")));
        }

        if (criteria.replan() != null) {
            return replaceInbound(criteria, example);
        }

        boolean exchangeMissing = !criteria.currency().equals("USD");
        boolean apartmentMissing = scenario == Scenario.APARTMENTS_DOWN && criteria.stays().contains("APARTMENT");
        var cards = new ArrayList<Card>();
        var warnings = new ArrayList<Warning>();
        if (exchangeMissing) {
            warnings.add(new Warning("EXCHANGE_RATE_UNAVAILABLE", "EXCHANGE", "Для этой валюты в примере нет курса."));
        }
        if (apartmentMissing) {
            warnings.add(new Warning("SOURCE_TIMEOUT", "APARTMENTS", "Квартиры не удалось проверить."));
        }

        BigDecimal nearest = null;
        for (DemoCatalog.Option option : example.options()) {
            String type = option.stay().type().toUpperCase(Locale.ROOT);
            if (!criteria.stays().contains(type) || apartmentMissing && type.equals("APARTMENT")) {
                continue;
            }
            if (!exchangeMissing && option.price().getTotal().compareTo(criteria.budget()) > 0) {
                if (nearest == null || option.price().getTotal().compareTo(nearest) < 0) {
                    nearest = option.price().getTotal();
                }
                continue;
            }
            var stay = mapper.createObjectNode()
                    .put("type", type).put("name", option.stay().name()).put("source", option.stay().source())
                    .put("checkIn", example.checkIn().toString()).put("checkOut", example.checkOut().toString())
                    .put("nights", ChronoUnit.DAYS.between(example.checkIn(), example.checkOut()));
            if (option.stay().rating() != null) {
                stay.put("rating", option.stay().rating());
            }
            cards.add(card(option, stay, exchangeMissing));
        }
        if (apartmentMissing && criteria.stays().equals(java.util.Set.of("APARTMENT"))) {
            DemoCatalog.Option cheapestKnownFlight = example.options().getFirst();
            cards.add(card(cheapestKnownFlight, null, exchangeMissing));
        }
        SearchJob.Status status = warnings.isEmpty() ? SearchJob.Status.COMPLETED : SearchJob.Status.PARTIAL;
        return new Result(status, List.copyOf(cards), cards.isEmpty() ? nearest : null, List.copyOf(warnings));
    }

    private Result replaceInbound(SearchInput.Criteria criteria, DemoCatalog.Example example) {
        var work = criteria.replan();
        JsonNode base = work.option();
        var stay = base.path("stay");
        var outbound = base.path("outbound");
        var previousInbound = base.path("inbound");
        var originalStay = base.path("price").path("originalStay");
        var stayPrice = base.path("price").path("stay");
        if (!criteria.currency().equals("USD") || !stayPrice.path("amount").isNumber()
                || !"USD".equals(stayPrice.path("currency").asString(""))
                || !SearchInput.sameJson(originalStay, stayPrice)
                || !stay.isObject() || !criteria.stays().contains(stay.path("type").asString(""))
                || !stay.path("checkIn").asString("").equals(criteria.outbound().toString())
                || !stay.path("checkOut").asString("").equals(criteria.inbound().toString())) {
            return noReplacement("REPLAN_PINNED_STAY_UNAVAILABLE",
                    "Для закреплённого жилья нет подтверждённой цены и дат в тестовом наборе.", null);
        }
        if (scenario == Scenario.NO_MORNING_REPLACEMENT && work.window() == SearchInput.Window.MORNING) {
            return noReplacement("REPLAN_NO_MATCH", "Другого обратного рейса в выбранное местное время не найдено.", null);
        }
        BigDecimal fixedLodging = stayPrice.path("amount").decimalValue();
        BigDecimal nearest = null;
        for (DemoCatalog.Option alternative : example.options()) {
            var back = alternative.inbound();
            if (!back.departure().toLocalDate().equals(criteria.inbound())
                    || !work.window().contains(back.departure().getHour())) continue;
            var candidateOutbound = mapper.createArrayNode().add(flight(alternative.outbound(), MOSCOW, ISTANBUL));
            var candidateInbound = mapper.createArrayNode().add(flight(back, ISTANBUL, MOSCOW));
            if (!SearchInput.sameJson(outbound, candidateOutbound) || SearchInput.sameJson(previousInbound, candidateInbound)) continue;
            // Тестовый каталог содержит цену согласованной пары, а не независимого обратного сегмента.
            BigDecimal roundTrip = alternative.price().roundTrip();
            BigDecimal total = roundTrip.add(fixedLodging);
            if (total.compareTo(criteria.budget()) > 0) {
                if (nearest == null || total.compareTo(nearest) < 0) nearest = total;
                continue;
            }
            var price = mapper.createObjectNode().put("status", "COMPLETE");
            price.putArray("exchangeRates");
            price.set("originalRoundTrip", money(roundTrip));
            price.set("roundTrip", money(roundTrip));
            price.set("originalStay", originalStay.deepCopy());
            price.set("stay", stayPrice.deepCopy());
            price.set("total", money(total));
            return new Result(SearchJob.Status.COMPLETED, List.of(new Card("Новый обратный рейс · исходное жильё",
                    outbound.deepCopy(), candidateInbound, stay.deepCopy(), price, total,
                    base.path("sources").isArray() ? base.path("sources").deepCopy() : mapper.createArrayNode(),
                    "Заменён обратный рейс; условия и жильё исходной карточки сохранены.")), null, List.of());
        }
        if (nearest != null) return noReplacement("REPLAN_BUDGET_EXCEEDED",
                "Замена превышает согласованный бюджет; прежний вариант остаётся доступен.", nearest);
        return noReplacement("REPLAN_NO_MATCH",
                "Другого обратного рейса в выбранное местное время не найдено.", null);
    }

    private static Result noReplacement(String code, String message, BigDecimal nearest) {
        return new Result(SearchJob.Status.COMPLETED, List.of(), nearest, List.of(new Warning(code, "FLIGHTS", message)));
    }

    private Card card(DemoCatalog.Option option, ObjectNode stay, boolean exchangeMissing) {
        boolean complete = stay != null && !exchangeMissing;
        var price = mapper.createObjectNode().put("status", complete ? "COMPLETE" : "PARTIAL");
        price.putArray("exchangeRates");
        price.set("originalRoundTrip", money(option.price().roundTrip()));
        if (!exchangeMissing) {
            price.set("roundTrip", money(option.price().roundTrip()));
        }
        if (stay != null) {
            price.set("originalStay", money(option.price().stay()));
            if (!exchangeMissing) {
                price.set("stay", money(option.price().stay()));
                price.set("total", money(option.price().getTotal()));
            }
        }
        var outbound = mapper.createArrayNode().add(flight(option.outbound(), MOSCOW, ISTANBUL));
        var inbound = mapper.createArrayNode().add(flight(option.inbound(), ISTANBUL, MOSCOW));
        var sources = mapper.createArrayNode().add("Google Flights");
        if (stay != null) {
            sources.add(option.stay().source());
        }
        return new Card(stay != null ? option.title() : "Подтверждён только перелёт",
                outbound, inbound, stay, price, complete ? option.price().getTotal() : null, sources);
    }

    private ObjectNode money(BigDecimal amount) {
        return mapper.createObjectNode().put("amount", amount).put("currency", "USD");
    }

    private ObjectNode flight(DemoCatalog.Flight flight, String fromZone, String toZone) {
        return mapper.createObjectNode().put("number", flight.number()).put("from", flight.from()).put("to", flight.to())
                .put("departure", LOCAL_TIME.format(flight.departure())).put("arrival", LOCAL_TIME.format(flight.arrival()))
                .put("departureTimeZone", fromZone).put("arrivalTimeZone", toZone);
    }

    record Card(String title, JsonNode outbound, JsonNode inbound, JsonNode stay, JsonNode price, BigDecimal total,
                JsonNode sources, String reason) {
        Card(String title, JsonNode outbound, JsonNode inbound, JsonNode stay, JsonNode price, BigDecimal total,
             JsonNode sources) {
            this(title, outbound, inbound, stay, price, total, sources, null);
        }
    }

    record Warning(String code, String source, String message) {
    }

    record Result(SearchJob.Status status, List<Card> options, BigDecimal nearest,
                  List<Warning> warnings) {
    }
}
