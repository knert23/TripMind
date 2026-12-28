package ru.tripmind.planning.search;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Currency;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.live.LivePlanningService;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Точечная переоценка перелёта; новая цена не выдаётся за актуальную цену всей поездки. */
final class LiveReplan {
    private LiveReplan() {}

    static FixtureSearch.Result execute(SearchInput.Criteria criteria, LivePlanningService service, JsonMapper mapper) {
        var pinned = pinned(criteria);
        if (pinned.isEmpty()) {
            return withoutCard(SearchJob.Status.FAILED, List.of(new FixtureSearch.Warning(
                    "REPLAN_PINNED_STAY_UNAVAILABLE", "SEARCH",
                    "Не удалось подтвердить даты и исходную стоимость закреплённого жилья. Поиск не запущен.")));
        }
        var original = pinned.get();
        var types = criteria.stays().stream().map(StayPort.Type::valueOf).collect(Collectors.toUnmodifiableSet());
        var request = new LivePlanningService.Request(criteria.origin(), criteria.destination(), criteria.outbound(),
                criteria.inbound(), criteria.adults(), new ProviderPrice(criteria.budget(),
                Currency.getInstance(criteria.currency())), types);
        var plan = service.replacement(request, original.outbound(), original.inbound(),
                departure -> criteria.replan().window().contains(departure.getHour()));
        var warnings = new ArrayList<FixtureSearch.Warning>();
        plan.warnings().forEach(w -> warnings.add(new FixtureSearch.Warning(w.code(), w.source(), w.message())));

        var candidates = plan.pairs().stream().map(pair -> new Candidate(pair.flight(), pair.price().snapshot(mapper)))
                .filter(c -> original.checkIn().equals(c.flight().outbound().getLast().arrivalLocal().toLocalDate())
                        && original.checkOut().equals(c.flight().inbound().getFirst().departureLocal().toLocalDate()))
                .toList();
        var best = candidates.stream().filter(c -> c.converted() == null || c.converted().compareTo(criteria.budget()) <= 0)
                .min(Comparator.comparing(Candidate::converted, Comparator.nullsLast(BigDecimal::compareTo))
                        .thenComparing(c -> c.flight().inbound().getFirst().departureLocal())
                        .thenComparing(c -> c.flight().sourceId()));
        if (best.isEmpty()) {
            if (!candidates.isEmpty()) {
                warnings.add(0, new FixtureSearch.Warning("REPLAN_BUDGET_EXCEEDED", "FLIGHTS",
                        "Новый перелёт сам превышает бюджет поездки. Исходная карточка остаётся доступной."));
            } else if (warnings.isEmpty()) {
                warnings.add(new FixtureSearch.Warning("REPLAN_NO_MATCH", "FLIGHTS",
                        "Другого подтверждённого утреннего рейса с тем же вылетом не найдено."));
            }
            return withoutCard(plan.incomplete() ? SearchJob.Status.FAILED : SearchJob.Status.COMPLETED, warnings);
        }

        var option = best.get();
        if (option.converted() == null) {
            warnings.add(new FixtureSearch.Warning("EXCHANGE_RATE_UNAVAILABLE", "EXCHANGE",
                    "Курс для новой цены перелёта не подтверждён. Показана цена в исходной валюте."));
        }
        String history = "Жильё сохранено из проверки " + original.checkedAt() +
                ". Его цену и доступность не перепроверяли; актуальная общая цена поездки неизвестна.";
        warnings.add(0, new FixtureSearch.Warning("STAY_PRICE_UNAVAILABLE", original.type().equals("HOTEL")
                ? "HOTELS" : "APARTMENTS", history));
        var price = option.price().set("originalStay", original.stayPrice().deepCopy());
        var sourceNames = new LinkedHashSet<String>();
        sourceNames.add(option.flight().source());
        sourceNames.add(original.stay().path("source").stringValue());
        if (!price.path("exchangeRates").isEmpty()) sourceNames.add("Frankfurter");
        var sources = mapper.createArrayNode();
        sourceNames.forEach(sources::add);
        var card = new FixtureSearch.Card("Новый утренний обратный рейс · архивное жильё",
                criteria.replan().option().path("outbound").deepCopy(),
                LiveSearchResult.segments(option.flight().inbound(), mapper), original.stay().deepCopy(), price, null,
                sources, history);
        return new FixtureSearch.Result(SearchJob.Status.PARTIAL, List.of(card), null, List.copyOf(warnings));
    }

    private static FixtureSearch.Result withoutCard(SearchJob.Status state, List<FixtureSearch.Warning> warnings) {
        return new FixtureSearch.Result(state, List.of(), null, List.copyOf(warnings));
    }

    private static Optional<Pinned> pinned(SearchInput.Criteria criteria) {
        var base = criteria.replan().option();
        var housing = base.path("stay");
        var prices = base.path("price");
        var money = prices.path("originalStay");
        try {
            if (!housing.isObject() || !criteria.stays().contains(housing.path("type").asString(""))
                    || housing.path("source").asString("").isBlank() || housing.path("name").asString("").isBlank()
                    || !"COMPLETE".equals(prices.path("status").asString(""))
                    || !money.path("amount").isNumber() || money.path("amount").decimalValue().signum() <= 0) {
                return Optional.empty();
            }
            Currency.getInstance(money.path("currency").asString(""));
            var checkIn = LocalDate.parse(housing.path("checkIn").asString(""));
            var checkOut = LocalDate.parse(housing.path("checkOut").asString(""));
            var checkedAt = Instant.parse(base.path("checkedAt").asString(""));
            var outbound = keys(base.path("outbound"));
            var inbound = keys(base.path("inbound"));
            if (!checkOut.isAfter(checkIn) || !housing.path("nights").isIntegralNumber()
                    || housing.path("nights").longValue() != ChronoUnit.DAYS.between(checkIn, checkOut)
                    || !outbound.getFirst().departure().toLocalDate().equals(criteria.outbound())
                    || !outbound.getLast().arrival().toLocalDate().equals(checkIn)
                    || !inbound.getFirst().departure().toLocalDate().equals(checkOut)
                    || !checkOut.equals(criteria.inbound())) {
                return Optional.empty();
            }
            return Optional.of(new Pinned(housing, money, housing.path("type").stringValue(), checkedAt,
                    checkIn, checkOut, outbound, inbound));
        } catch (DateTimeException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static List<FlightPort.SegmentKey> keys(JsonNode legs) {
        if (!legs.isArray() || legs.isEmpty() || legs.size() > 8) {
            throw new IllegalArgumentException("Не подтверждены сегменты исходной пары.");
        }
        var result = new ArrayList<FlightPort.SegmentKey>();
        for (JsonNode leg : legs) {
            String number = leg.path("number").asString(""), from = leg.path("from").asString(""),
                    to = leg.path("to").asString("");
            if (number.isBlank() || !from.matches("[A-Z]{3}") || !to.matches("[A-Z]{3}")) {
                throw new IllegalArgumentException("Некорректный исходный сегмент.");
            }
            var departure = LocalDateTime.parse(leg.path("departure").asString(""));
            var departureZone = ZoneId.of(leg.path("departureTimeZone").asString(""));
            var arrival = LocalDateTime.parse(leg.path("arrival").asString(""));
            var arrivalZone = ZoneId.of(leg.path("arrivalTimeZone").asString(""));
            if (departureZone.getRules().getValidOffsets(departure).size() != 1
                    || arrivalZone.getRules().getValidOffsets(arrival).size() != 1) {
                throw new IllegalArgumentException("Неоднозначное локальное время исходного рейса.");
            }
            result.add(new FlightPort.SegmentKey(number, from, to, departure, departureZone, arrival, arrivalZone));
        }
        return List.copyOf(result);
    }

    private record Pinned(JsonNode stay, JsonNode stayPrice, String type, Instant checkedAt, LocalDate checkIn,
                          LocalDate checkOut, List<FlightPort.SegmentKey> outbound, List<FlightPort.SegmentKey> inbound) {}

    private record Candidate(FlightPort.Offer flight, ObjectNode price) {
        BigDecimal converted() {
            JsonNode amount = price.path("roundTrip").path("amount");
            return amount.isNumber() ? amount.decimalValue() : null;
        }
    }
}
