package ru.tripmind.planning.live;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.tripmind.planning.live.LivePlanningService.Candidate;
import ru.tripmind.planning.live.LivePlanningService.Request;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.ExchangeRatePort;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static ru.tripmind.planning.port.StayPort.Type.APARTMENT;
import static ru.tripmind.planning.port.StayPort.Type.HOTEL;

class OptionRankerTest {
    private static final LocalDate OUT = LocalDate.parse("2027-06-10");
    private static final LocalDate BACK = LocalDate.parse("2027-06-17");
    private static final LocalDate ON = LocalDate.parse("2026-12-20");
    private static final Currency USD = Currency.getInstance("USD");
    private static final Currency RUB = Currency.getInstance("RUB");
    private static final Set<StayPort.Type> BOTH = Set.of(HOTEL, APARTMENT);
    private final OptionRanker ranker = new OptionRanker();
    private final PlaceDirectory.Route route;

    OptionRankerTest() throws Exception {
        route = new PlaceDirectory(JsonMapper.builder().build()).route("RU:MOW", "TR:IST").orElseThrow();
    }

    @Test
    void beachSignalReservesASlotButNeverOverridesBudgetOrCheapest() {
        var offers = new ArrayList<>(setA(USD, (a,b,d) -> Optional.empty()));
        offers.add(candidate("Beach Hotel", HOTEL, false, "800", "390", OUT, BACK, USD, (a,b,d) -> Optional.empty()));
        var request = new Request("RU:MOW", "TR:IST", OUT, BACK, 2, price("1200", USD), BOTH, true);
        var result = ranker.rank(request, route, offers);
        assertEquals(3, result.options().size());
        assertEquals(OptionRanker.Reason.CHEAPEST, result.options().getFirst().reason());
        assertEquals(OptionRanker.Reason.BEACH, result.options().get(1).reason());
        assertEquals("Beach Hotel", result.options().get(1).candidate().stay().name());
    }

    @Test
    void allSevenExactAFilterCasesAndNearestCase() {
        var options = setA(USD, (a,b,d) -> {
            fail("USD to USD must not request a rate");
            return Optional.empty();
        });
        check(options, "949.99", BOTH, List.of());
        check(options, "950.00", BOTH, List.of("A1"));
        check(options, "1000.00", Set.of(APARTMENT), List.of());
        check(options, "1088.00", BOTH, List.of("A1", "A2"));
        check(options, "1200.00", Set.of(HOTEL), List.of("A1", "A2"));
        check(options, "1200.00", Set.of(APARTMENT), List.of("A3"));
        check(options, "1200.00", BOTH, List.of("A1", "A2", "A3"));
        assertEquals(Optional.of(new BigDecimal("950.00")), rank(options, "949.99", BOTH, USD).nearest());
        assertEquals(Optional.of(new BigDecimal("1134.90")), rank(options, "1000.00", Set.of(APARTMENT), USD).nearest());
        assertTrue(rank(options, "1088.00", BOTH, USD).nearest().isEmpty());
        var ranked = rank(options, "1200.00", BOTH, USD).options();
        assertEquals(List.of(OptionRanker.Reason.CHEAPEST, OptionRanker.Reason.CONVENIENT_RETURN,
                OptionRanker.Reason.OTHER_STAY_TYPE), ranked.stream().map(OptionRanker.Ranked::reason).toList());
    }

    @Test
    void orderAndIdentityStableAcrossShufflesAndExactTies() {
        var inputs = new ArrayList<>(setA(USD, (a,b,d) -> Optional.empty()));
        inputs.add(inputs.getFirst());
        inputs.add(candidate("Tie hotel", HOTEL, true, "771", "179", OUT, BACK, USD, (a,b,d) -> Optional.empty()));
        inputs.add(candidate("Fourth offer", HOTEL, false, "807", "299", OUT, BACK, USD, (a,b,d) -> Optional.empty()));
        var expected = ids(rank(inputs, "1200.00", BOTH, USD));
        assertEquals(3, expected.size());
        assertEquals("Tie hotel", expected.getFirst(), "точная ничья цен отдаётся удобному возвращению");
        for (int seed = 0; seed < 35; seed++) {
            Collections.shuffle(inputs, new Random(seed));
            assertEquals(expected, ids(rank(inputs, "1200.00", BOTH, USD)));
        }
        var repeatsOnly = rank(List.of(inputs.getFirst(), inputs.getFirst()), "1200.00", BOTH, USD);
        assertEquals(1, repeatsOnly.options().size());
    }

    @Test
    void currencyIsExactAndMissingFxDoesNotCreateABudgetMatchOrThirdCard() {
        ExchangeRatePort fx = (from, to, date) -> Optional.of(
                new ExchangeRatePort.Rate(from, to, ON, new BigDecimal("90")));
        var rub = setA(RUB, fx);
        var matched = rank(rub, "85500.00", BOTH, RUB);
        assertEquals(List.of("A1"), ids(matched));
        assertEquals(new BigDecimal("85500.00"), matched.options().getFirst().candidate().price().total().orElseThrow().amount());
        assertEquals(new BigDecimal("102141.00"), rub.getLast().price().total().orElseThrow().amount());
        var missing = rank(setA(RUB, (a,b,d) -> Optional.empty()), "120000.00", BOTH, RUB);
        assertTrue(missing.nearest().isEmpty());
        assertEquals(1, missing.options().size());
        var incomplete = missing.options().getFirst();
        assertEquals(OptionRanker.Reason.UNCONFIRMED, incomplete.reason());
        assertTrue(incomplete.candidate().price().total().isEmpty());
        var snapshot = incomplete.candidate().price().snapshot(JsonMapper.builder().build());
        assertEquals("USD", snapshot.path("originalRoundTrip").path("currency").stringValue());
        assertEquals("USD", snapshot.path("originalStay").path("currency").stringValue());
        assertFalse(snapshot.has("total"));
    }

    @Test
    void excludesMismatchedDaysAirportsTypesAndEmptyStaysEvenWhenCheaper() {
        var options = new ArrayList<>(setA(USD, (a,b,d) -> Optional.empty()));
        var wrongHotelDay = candidate("wrong stay", HOTEL, true, "100", "100", OUT.plusDays(1), BACK, USD,
                (a,b,d) -> Optional.empty());
        options.add(wrongHotelDay);
        var first = options.getFirst();
        var original = first.flight().outbound().getFirst();
        var wrong = new FlightPort.Segment(original.number(), original.carrier(), "TXL", original.arrivalAirport(),
                original.departureLocal(), original.departureZone(), original.arrivalLocal(), original.arrivalZone());
        options.add(new Candidate(new FlightPort.Offer("Google Flights", "wrong airport", List.of(wrong),
                first.flight().inbound(), first.flight().groupTotal()), first.stay(), first.price()));
        var wrongDay = new FlightPort.Segment(original.number(), original.carrier(), original.departureAirport(),
                original.arrivalAirport(), original.departureLocal().plusDays(1), original.departureZone(),
                original.arrivalLocal().plusDays(1), original.arrivalZone());
        options.add(new Candidate(new FlightPort.Offer("Google Flights", "wrong day", List.of(wrongDay),
                first.flight().inbound(), first.flight().groupTotal()), wrongHotelDay.stay(), wrongHotelDay.price()));
        check(options, "1200.00", Set.of(HOTEL), List.of("A1", "A2"));
    }

    private void check(List<Candidate> candidates, String amount, Set<StayPort.Type> types, List<String> ids) {
        assertEquals(ids, ids(rank(candidates, amount, types, USD)));
    }

    private OptionRanker.Ranking rank(List<Candidate> candidates, String budget, Set<StayPort.Type> types, Currency currency) {
        var request = new Request("RU:MOW", "TR:IST", OUT, BACK, 2, price(budget, currency), types);
        return ranker.rank(request, route, candidates);
    }

    private static List<String> ids(OptionRanker.Ranking r) {
        return r.options().stream().map(item -> item.candidate().stay().sourceId()).toList();
    }

    private static List<Candidate> setA(Currency target, ExchangeRatePort rates) {
        return List.of(candidate("A1", HOTEL, false, "771", "179", OUT, BACK, target, rates),
                candidate("A2", HOTEL, true, "807", "281", OUT, BACK, target, rates),
                candidate("A3", APARTMENT, false, "771", "363.90", OUT, BACK, target, rates));
    }

    private static Candidate candidate(String id, StayPort.Type type, boolean day, String air, String housing,
                                       LocalDate checkIn, LocalDate checkOut, Currency target, ExchangeRatePort rates) {
        var moscow = ZoneId.of("Europe/Moscow");
        var istanbul = ZoneId.of("Europe/Istanbul");
        var out = new FlightPort.Segment("PC 387", "Pegasus", "VKO", "SAW",
                LocalDateTime.parse("2027-06-10T04:00"), moscow, LocalDateTime.parse("2027-06-10T08:10"), istanbul);
        var back = new FlightPort.Segment(day ? "PC 388" : "PC 386", "Pegasus", "SAW", "VKO",
                LocalDateTime.parse(day ? "2027-06-17T09:45" : "2027-06-17T22:40"), istanbul,
                LocalDateTime.parse(day ? "2027-06-17T14:00" : "2027-06-18T02:55"), moscow);
        var flight = new FlightPort.Offer("Google Flights", day ? "day" : "night", List.of(out), List.of(back), price(air, USD));
        var stay = new StayPort.Offer(type == HOTEL ? "Google Hotels" : "Airbnb", id, id, type, checkIn, checkOut, null,
                price(housing, USD));
        var quote = new BudgetPricing(rates).quote(Optional.of(flight.groupTotal()), Optional.of(stay.stayTotal()), target, ON);
        return new Candidate(flight, stay, quote);
    }

    private static ProviderPrice price(String amount, Currency currency) {
        return new ProviderPrice(new BigDecimal(amount), currency);
    }
}
