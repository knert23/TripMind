package ru.tripmind.planning.live;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.tripmind.integration.http.LivePlanningTestServer;
import ru.tripmind.planning.port.ProviderPrice;
import ru.tripmind.planning.port.StayPort;

import static org.junit.jupiter.api.Assertions.*;

class LivePlanningServiceTest {
    private static final LocalDate OUT = LocalDate.parse("2027-06-10");
    private static final LocalDate BACK = LocalDate.parse("2027-06-17");

    @Test
    void statutoryGroupPriceAndHotelPeriodAreComposedThroughRealAdapters() throws Exception {
        try (var server = new LivePlanningTestServer(false)) {
            var plans = server.service().plan(request(StayPort.Type.HOTEL));
            var a1 = plans.stream().filter(item -> "PC 386".equals(item.flight().inbound().getFirst().number())
                    && "Fixture Hotel A1".equals(item.stay().name())).findFirst().orElseThrow();
            assertEquals(new BigDecimal("950.00"), a1.price().total().orElseThrow().amount());
            assertEquals("Google Flights", a1.flight().source());
            assertEquals("Google Hotels", a1.stay().source());
            assertEquals("USD", a1.price().total().orElseThrow().currency().getCurrencyCode());
            assertEquals(LocalDate.parse("2027-06-18"), a1.flight().inbound().getLast().arrivalLocal().toLocalDate());
            assertEquals(BACK, a1.stay().checkOut());
            assertEquals(7, ChronoUnit.DAYS.between(a1.stay().checkIn(), a1.stay().checkOut()));
            var names = plans.stream().map(p -> p.stay().name()).distinct().toList();
            assertEquals(List.of("Fixture Hotel A1", "Fixture Hotel A2", "Fixture Unrated"), names);
            assertNull(plans.stream().filter(c -> "Fixture Unrated".equals(c.stay().name()))
                    .findFirst().orElseThrow().stay().rating());
            var queries = server.queries().stream().filter(q -> "google_hotels".equals(q.get("engine"))).toList();
            assertEquals(1, queries.size(), "один запрос жилья на одинаковый период при разных парах");
            assertEquals("2027-06-10", queries.getFirst().get("check_in_date"));
            assertEquals("2027-06-17", queries.getFirst().get("check_out_date"));
            assertEquals("2", queries.getFirst().get("adults"));
            assertEquals(0, server.fxCalls());
        }
    }

    @Test
    void usesLastOutboundArrivalAndFirstReturnDepartureAcrossConnections() throws Exception {
        try (var server = new LivePlanningTestServer(true)) {
            var plans = server.service().plan(request(StayPort.Type.HOTEL));
            var a1 = plans.stream().filter(item -> "PC 386".equals(item.flight().inbound().getFirst().number())
                    && "Fixture Hotel A1".equals(item.stay().name())).findFirst().orElseThrow();
            assertEquals(2, a1.flight().outbound().size());
            assertEquals(2, a1.flight().inbound().size());
            assertEquals(OUT, a1.flight().outbound().getFirst().arrivalLocal().toLocalDate());
            assertEquals(OUT.plusDays(1), a1.stay().checkIn());
            assertEquals(BACK.plusDays(1), a1.flight().inbound().getLast().departureLocal().toLocalDate());
            assertEquals(BACK, a1.stay().checkOut());
            assertEquals(6, ChronoUnit.DAYS.between(a1.stay().checkIn(), a1.stay().checkOut()));
            assertTrue(server.queries().stream().anyMatch(q -> "google_hotels".equals(q.get("engine"))
                    && "2027-06-11".equals(q.get("check_in_date")) && "2027-06-17".equals(q.get("check_out_date"))));
            assertEquals(new BigDecimal("950.00"), a1.price().total().orElseThrow().amount());
        }
    }

    @Test
    void noHotelSubstitutionAndNoProvidersInsideTransaction() throws Exception {
        try (var server = new LivePlanningTestServer(false)) {
            var service = server.service();
            var apartmentCandidates = service.plan(request(StayPort.Type.APARTMENT));
            assertFalse(apartmentCandidates.isEmpty());
            assertTrue(apartmentCandidates.stream().allMatch(c -> c.stay().type() == StayPort.Type.APARTMENT));
            assertTrue(server.queries().stream().noneMatch(q -> "google_hotels".equals(q.get("engine"))));
            int before = server.queries().size();
            try {
                TransactionSynchronizationManager.setActualTransactionActive(true);
                assertThrows(IllegalStateException.class, () -> service.plan(request(StayPort.Type.HOTEL)));
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
            assertEquals(before, server.queries().size());
        }
    }

    @Test
    void rankApartmentsThroughLoopbackWithoutAskingForHotels() throws Exception {
        try (var server = new LivePlanningTestServer(false)) {
            var result = server.service().outcome(request(StayPort.Type.APARTMENT));
            assertFalse(result.ranking().options().isEmpty());
            assertTrue(result.ranking().options().stream()
                    .allMatch(card -> card.candidate().stay().type() == StayPort.Type.APARTMENT));
            assertTrue(server.queries().stream().noneMatch(q -> "google_hotels".equals(q.get("engine"))));
        }
    }

    @Test
    void fullAirbnbEvidenceCanExistWhenNoApartmentRanks() throws Exception {
        try (var upstream = new LivePlanningTestServer(false)) {
            var service = upstream.service();
            var standard = request(StayPort.Type.APARTMENT);
            var lowBudget = new LivePlanningService.Request(standard.originId(), standard.destinationId(),
                    OUT, BACK, 2, new ProviderPrice(BigDecimal.ONE, Currency.getInstance("USD")), standard.stayTypes());
            assertTrue(service.outcome(lowBudget).ranking().options().isEmpty());
            var candidates = service.plan(lowBudget);
            var line = AirbnbCandidateEvidence.select(lowBudget, candidates).orElseThrow();
            assertTrue(line.contains("stage=PRE_RANK_ONLY"));
            assertTrue(line.contains("AIRBNB:/price/extracted_total_with_taxes="));
            assertTrue(line.contains(" candidateTotal="));
            assertTrue(line.endsWith(" fxRequired=false"));
            assertEquals(line, AirbnbCandidateEvidence.select(lowBudget, candidates.reversed()).orElseThrow());
            assertTrue(AirbnbCandidateEvidence.select(lowBudget, List.of()).isEmpty());
        }
    }

    private static LivePlanningService.Request request(StayPort.Type type) {
        return new LivePlanningService.Request("RU:MOW", "TR:IST", OUT, BACK, 2,
                new ProviderPrice(new BigDecimal("1200.00"), Currency.getInstance("USD")), Set.of(type));
    }
}
