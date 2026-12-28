package ru.tripmind.planning.search;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import ru.tripmind.integration.http.ProviderFailure;
import ru.tripmind.persistence.SearchJob;
import ru.tripmind.planning.live.LivePlanningService;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.FlightPort;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.tripmind.planning.port.StayPort.Type.*;

class LiveSearchD6Test {
    private static final Currency USD = Currency.getInstance("USD");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void allSourcesSuccessfullyEmptyIsNotAFailure() throws Exception {
        var result = map(q -> List.of(flight(true)), Map.of(HOTEL, q -> List.of(), APARTMENT, q -> List.of()), "HOTEL","APARTMENT");
        assertEquals(SearchJob.Status.COMPLETED, result.status());
        assertTrue(result.options().isEmpty());
        assertTrue(result.warnings().isEmpty());
    }

    @Test
    void parallelApartmentFailureKeepsVerifiedHotelAndDeduplicatesIdenticalPeriods() throws Exception {
        var both = new CountDownLatch(2);
        var hotels = new AtomicInteger();
        var apartments = new AtomicInteger();
        var result = map(q -> List.of(flight(true), flight(true)), Map.of(
                HOTEL, q -> {
                    hotels.incrementAndGet();
                    rendezvous(both);
                    return List.of(stay(q));
                },
                APARTMENT, q -> {
                    apartments.incrementAndGet();
                    rendezvous(both);
                    throw upstream();
                }), "HOTEL","APARTMENT");
        assertEquals(1, hotels.get());
        assertEquals(1, apartments.get());
        assertEquals(SearchJob.Status.PARTIAL, result.status());
        assertEquals(1, result.options().size());
        assertEquals(new BigDecimal("950.00"), result.options().getFirst().total());
        assertEquals("APARTMENTS", result.warnings().getFirst().source());
        assertEquals("SOURCE_UNAVAILABLE", result.warnings().getFirst().code());
    }

    @Test
    void onlyUnavailableApartmentsLeavesVerifiedFlightWithoutHotelOrCombinedPrice() throws Exception {
        var hotelCalls = new AtomicInteger();
        var result = map(q -> List.of(flight(true)), Map.of(
                HOTEL, q -> { hotelCalls.incrementAndGet(); return List.of(stay(q)); },
                APARTMENT, q -> { throw upstream(); }), "APARTMENT");
        assertEquals(0, hotelCalls.get());
        assertEquals(SearchJob.Status.PARTIAL, result.status());
        var card = result.options().getFirst();
        assertNull(card.stay());
        assertNull(card.total());
        assertEquals("PARTIAL", card.price().path("status").asString());
        assertFalse(card.price().has("total"));
        assertEquals(0, BigDecimal.valueOf(771).compareTo(card.price().at("/originalRoundTrip/amount").decimalValue()));
        assertEquals(1, card.outbound().size());
        assertEquals(1, card.inbound().size());
    }

    @Test
    void missingFlightPriceKeepsStayAndCannotCreateABudgetTotal() throws Exception {
        var result = map(q -> List.of(flight(false)), Map.of(HOTEL, q -> List.of(stay(q))), "HOTEL");
        assertEquals(SearchJob.Status.PARTIAL, result.status());
        var option = result.options().getFirst();
        assertEquals("Нет оценки", option.stay().path("rating").asString());
        assertEquals(0, BigDecimal.valueOf(179).compareTo(option.price().at("/originalStay/amount").decimalValue()));
        assertFalse(option.price().has("roundTrip"));
        assertFalse(option.price().has("total"));
        assertNull(option.total());
        assertEquals("FLIGHT_PRICE_UNAVAILABLE", result.warnings().getFirst().code());
    }

    @Test
    void failedFlightDependencyNeverInventsDatesOrDataAndEndsAsFailed() throws Exception {
        var lodging = new AtomicInteger();
        var result = map(q -> { throw upstream(); }, Map.of(HOTEL, q -> { lodging.incrementAndGet(); throw upstream(); }), "HOTEL");
        assertEquals(0, lodging.get());
        assertEquals(SearchJob.Status.FAILED, result.status());
        assertTrue(result.options().isEmpty());
        assertFalse(result.warnings().isEmpty());
        assertFalse(result.warnings().toString().contains("sensitive-url"));
    }

    private static ProviderFailure upstream() {
        var failure = mock(ProviderFailure.class);
        when(failure.kind()).thenReturn(ProviderFailure.Kind.UPSTREAM);
        when(failure.getMessage()).thenReturn("https://sensitive-url.example");
        return failure;
    }

    private static void rendezvous(CountDownLatch latch) {
        latch.countDown();
        try {
            assertTrue(latch.await(2, TimeUnit.SECONDS), "источники жилья должны стартовать параллельно");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static FixtureSearch.Result map(FlightPort flights, Map<StayPort.Type, StayPort> stays, String... types) throws Exception {
        var planner = new LivePlanningService(new PlaceDirectory(JSON), flights, stays,
                new BudgetPricing((f, t, d) -> Optional.empty()), Clock.systemUTC());
        @SuppressWarnings("unchecked")
        var provider = (ObjectProvider<LivePlanningService>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(planner);
        var criteria = JSON.createObjectNode().put("originCityId","RU:MOW").put("destinationCityId","TR:IST")
                .put("outboundDate","2027-06-10").put("returnDate","2027-06-17").put("adults",2);
        criteria.putObject("budget").put("amount", 1200).put("currency", "USD");
        var selected = criteria.putArray("stayTypes");
        for (String type : types) selected.add(type);
        var environment = new MockEnvironment().withProperty("tripmind.providers.mode", "live");
        environment.setActiveProfiles("dev");
        var fixture = mock(FixtureSearch.class);
        var result = LiveSearchResult.execute(SearchInput.Criteria.parse(criteria), environment, fixture, provider, JSON);
        verifyNoInteractions(fixture);
        return result;
    }

    private static FlightPort.Offer flight(boolean priced) {
        var moscow = ZoneId.of("Europe/Moscow");
        var istanbul = ZoneId.of("Europe/Istanbul");
        return new FlightPort.Offer("Google Flights", "test-flight",
                List.of(new FlightPort.Segment("PC 387","Fixture Air","VKO","SAW",
                        LocalDateTime.parse("2027-06-10T04:00"), moscow, LocalDateTime.parse("2027-06-10T08:10"), istanbul)),
                List.of(new FlightPort.Segment("PC 386","Fixture Air","SAW","VKO",
                        LocalDateTime.parse("2027-06-17T22:40"), istanbul, LocalDateTime.parse("2027-06-18T02:55"), moscow)),
                priced ? new ProviderPrice(new BigDecimal("771"), USD) : null);
    }

    private static StayPort.Offer stay(StayPort.Query query) {
        return new StayPort.Offer("Google Hotels", "t27-stay", "Fixture Hotel", query.type(), query.checkIn(),
                query.checkOut(), null, new ProviderPrice(new BigDecimal("179"), USD));
    }
}
