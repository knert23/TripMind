package ru.tripmind.planning.search;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import ru.tripmind.integration.searchapi.StayMapper;
import java.util.Currency;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.live.LivePlanningService;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.StayPort;
import ru.tripmind.planning.port.ProviderPrice;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

final class LiveSearchResult {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    private LiveSearchResult() {}

    static boolean selected(Environment environment) {
        return environment.acceptsProfiles(Profiles.of("dev & !test & !demo"))
                && "live".equalsIgnoreCase(environment.getProperty("tripmind.providers.mode"));
    }

    static FixtureSearch.Result execute(SearchInput.Criteria criteria, Environment environment, FixtureSearch fixture,
                                        ObjectProvider<LivePlanningService> live, JsonMapper mapper) {
        if (!selected(environment)) {
            return fixture.execute(criteria);
        }
        var planning = live.getIfAvailable();
        if (planning == null) {
            return new FixtureSearch.Result(SearchJob.Status.FAILED, List.of(), null, List.of(
                    new FixtureSearch.Warning("LIVE_PROVIDERS_UNAVAILABLE", "SEARCH",
                            "Рабочие поставщики не настроены. Тестовые цены не использовались.")));
        }
        if (criteria.adults() > 9) {
            return new FixtureSearch.Result(SearchJob.Status.FAILED, List.of(), null, List.of(
                    new FixtureSearch.Warning("GROUP_NOT_SUPPORTED", "FLIGHTS",
                            "Поставщик рейсов поддерживает не более девяти взрослых в одном запросе.")));
        }
        return criteria.replan() == null ? map(criteria, planning, mapper)
                : LiveReplan.execute(criteria, planning, mapper);
    }

    private static FixtureSearch.Result map(SearchInput.Criteria criteria, LivePlanningService planner,
                                           JsonMapper mapper) {
        var budget = new ProviderPrice(criteria.budget(), Currency.getInstance(criteria.currency()));
        var types = criteria.stays().stream().map(StayPort.Type::valueOf).collect(Collectors.toUnmodifiableSet());
        var requested = new LivePlanningService.Request(criteria.origin(), criteria.destination(), criteria.outbound(),
                criteria.inbound(), criteria.adults(), budget, types, criteria.data().path("interests").values().stream()
                        .anyMatch(i -> "пляж".equals(i.asString(""))));
        var outcome = planner.outcome(requested);
        var warnings = outcome.warnings().stream()
                .map(warning -> new FixtureSearch.Warning(warning.code(), warning.source(), warning.message())).toList();
        var cards = new ArrayList<FixtureSearch.Card>();
        var result = outcome.ranking();
        for (var ranked : result.options()) {
            var candidate = ranked.candidate();
            var quote = candidate.price();
            BigDecimal total = quote.total().map(ProviderPrice::amount).orElse(null);
            var offer = candidate.stay();
            var stay = mapper.createObjectNode().put("type", offer.type().name()).put("name", offer.name())
                    .put("source", offer.source()).put("checkIn", offer.checkIn().toString())
                    .put("checkOut", offer.checkOut().toString())
                    .put("nights", ChronoUnit.DAYS.between(offer.checkIn(), offer.checkOut()));
            stay.put("rating", StayMapper.hotelRatingLabel(offer.rating()));
            var flight = candidate.flight();
            var snapshot = quote.snapshot(mapper);
            var sourceNames = new LinkedHashSet<>(List.of(flight.source(), offer.source()));
            if (!snapshot.path("exchangeRates").isEmpty()) sourceNames.add("Frankfurter");
            var sources = mapper.createArrayNode();
            sourceNames.forEach(sources::add);
            var title = flight.outbound().getFirst().number() + " / " + flight.inbound().getFirst().number()
                    + " · " + offer.name();
            int count = title.codePointCount(0, title.length());
            if (count > 200) {
                title = title.substring(0, title.offsetByCodePoints(0, 199)) + "…";
            }
            cards.add(new FixtureSearch.Card(title, segments(flight.outbound(), mapper), segments(flight.inbound(), mapper),
                    stay, snapshot, total, sources, ranked.reason().text()));
            LivePriceEvidence.record(cards.size(), criteria.adults(), candidate);
        }
        outcome.flightOnly().ifPresent(fragment -> {
            var flight = fragment.flight();
            var snapshot = fragment.price().snapshot(mapper);
            var sources = mapper.createArrayNode().add(flight.source());
            if (!snapshot.path("exchangeRates").isEmpty()) sources.add("Frankfurter");
            var title = flight.outbound().getFirst().number() + " / " + flight.inbound().getFirst().number()
                    + " · Только перелёт";
            cards.add(new FixtureSearch.Card(title, segments(flight.outbound(), mapper), segments(flight.inbound(), mapper),
                    null, snapshot, null, sources, "Проживание не подтверждено; общей цены поездки нет."));
        });
        return new FixtureSearch.Result(SearchJob.Status.valueOf(outcome.state().name()),
                List.copyOf(cards), result.nearest().orElse(null), warnings);
    }

    static ArrayNode segments(List<FlightPort.Segment> legs, JsonMapper mapper) {
        var array = mapper.createArrayNode();
        for (var leg : legs) {
            array.addObject().put("number", leg.number()).put("from", leg.departureAirport())
                    .put("to", leg.arrivalAirport()).put("departure", LOCAL.format(leg.departureLocal()))
                    .put("arrival", LOCAL.format(leg.arrivalLocal())).put("departureTimeZone", leg.departureZone().getId())
                    .put("arrivalTimeZone", leg.arrivalZone().getId());
        }
        return array;
    }
}
