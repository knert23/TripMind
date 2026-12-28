package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import ru.tripmind.config.ProviderClientConfiguration;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.integration.searchapi.AirbnbResponseException;
import ru.tripmind.integration.searchapi.SearchApiAirbnb;
import ru.tripmind.integration.searchapi.StayMapper;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class SearchApiAirbnbHttpTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final Currency usd = Currency.getInstance("USD");
    private final LocalDate start = LocalDate.of(2027, 6, 10);
    private final LocalDate end = LocalDate.of(2027, 6, 17);

    @Test
    void localD4UsesOnlyEntireApartmentsAndConfirmedTaxInclusiveWholeStayPrice() throws Exception {
        try (var file = getClass().getResourceAsStream("/providers/airbnb.json")) {
            assertNotNull(file);
            withPayload(new String(file.readAllBytes(), StandardCharsets.UTF_8), (adapter, calls, request) -> {
                assertThrows(IllegalArgumentException.class, () -> adapter.find(query("TR:UNKNOWN", 2)));
                assertThrows(IllegalArgumentException.class, () -> adapter.find(query("TR:IST", 17)));
                assertEquals(0, calls.get());
                var apartments = adapter.find(query("TR:IST", 2));
                assertEquals(1, calls.get());
                assertEquals(Map.of("engine", "airbnb", "q", "Стамбул, TR", "check_in_date", "2027-06-10",
                        "check_out_date", "2027-06-17", "adults", "2", "currency", "USD", "type_of_place", "entire_home",
                        "property_types", "apartment", "include_taxes", "true", "airbnb_domain", "airbnb.com"), request.get());
                assertEquals(List.of("fixture-apartment-a3", "fixture-apartment-no-tax-total"),
                        apartments.stream().map(StayPort.Offer::sourceId).toList());
                var comparable = apartments.stream().filter(offer -> offer.stayTotal() != null).toList();
                assertEquals(1, comparable.size());
                var confirmed = comparable.getFirst();
                assertEquals("Airbnb", confirmed.source());
                assertEquals(StayPort.Type.APARTMENT, confirmed.type());
                assertEquals(usd, confirmed.stayTotal().currency());
                assertEquals(0, new BigDecimal("363.90").compareTo(confirmed.stayTotal().amount()));
                assertEquals(7, ChronoUnit.DAYS.between(confirmed.checkIn(), confirmed.checkOut()));
                assertEquals("4.5", StayMapper.apartmentRatingLabel(confirmed.rating()));
                assertNull(apartments.getLast().stayTotal());
                assertNull(apartments.getLast().rating());
                assertEquals("Нет оценки", StayMapper.apartmentRatingLabel(apartments.getLast().rating()));
            });
        }
    }

    @Test
    void documentedShapeWithoutTypeRequiresConfirmedFiltersAndRejectsRoomDescriptions() throws Exception {
        withPayload("""
                {"search_parameters":{"currency":"USD","check_in_date":"2027-6-10","check_out_date":"2027-6-17",
                   "adults":"2","type_of_place":"entire_home","property_types":"apartment"},
                 "search_information":{"check_in_date":"2027-06-10","check_out_date":"2027-06-17","adults":2},
                 "properties":[{"id":"fixture-valid","title":"Unit","description":"Apartment in Istanbul",
                   "price":{"extracted_total_with_taxes":363.9,"extracted_qualifier":7}},
                  {"id":"fixture-room","title":"A room","description":"Hotel room in Istanbul",
                   "price":{"extracted_total_with_taxes":90,"extracted_qualifier":7}},
                  {"id":"fixture-night","title":"Different stay","description":"Apartment in Istanbul",
                   "price":{"extracted_total_with_taxes":45,"extracted_qualifier":1}},
                  {"id":"fixture-other-group","title":"Wrong group","adults":1,
                   "price":{"extracted_total_with_taxes":45,"extracted_qualifier":7}},
                  {"id":"fixture-other-link","title":"Wrong linked period",
                   "booking_link":"https://www.airbnb.com/rooms/fixture?check_in=2027-06-11&check_out=2027-06-17&adults=2",
                   "price":{"extracted_total_with_taxes":45,"extracted_qualifier":7}},
                  {"id":"fixture-explicit-room","title":"Private room","room_type":"private_room",
                   "price":{"extracted_total_with_taxes":45,"extracted_qualifier":7}}]}
                """, (adapter, calls, request) -> {
            assertEquals(List.of("fixture-valid"), adapter.find(query("TR:IST", 2)).stream()
                    .map(StayPort.Offer::sourceId).toList());
        });
        withPayload("""
                {"search_parameters":{"currency":"USD","check_in_date":"2027-06-10","check_out_date":"2027-06-17",
                  "adults":2,"type_of_place":"entire_home"},
                 "properties":[{"id":"fixture-untyped","title":"Unconfirmed category",
                  "description":"Apartment in Istanbul","price":{"extracted_total_with_taxes":363.9}}]}
                """, (adapter, calls, request) -> assertTrue(adapter.find(query("TR:IST", 2)).isEmpty()));
    }

    @Test
    void rejectsDifferentReturnedStayRatherThanShowingAnyPrice() throws Exception {
        withPayload("""
                {"search_parameters":{"currency":"USD","check_in_date":"2027-06-10","check_out_date":"2027-06-17","adults":2},
                 "search_information":{"check_in_date":"2027-06-10","check_out_date":"2027-06-16","adults":2},
                 "properties":[{"id":"fixture-wrong","title":"Wrong period","type":"Entire rental unit",
                  "price":{"extracted_total_with_taxes":363.9}}]}
                """, (adapter, calls, request) -> {
            var failure = assertThrows(AirbnbResponseException.class, () -> adapter.find(query("TR:IST", 2)));
            assertEquals(AirbnbResponseException.Kind.SEARCH_MISMATCH, failure.kind());
        });
    }

    @Test
    void demoStaysOfflineAndLiveOnlyWiresTheTwoDiscreteStayAdapters() throws Exception {
        var places = new PlaceDirectory(json);
        var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(JsonMapper.class, () -> json)
                .withBean(PlaceDirectory.class, () -> places)
                .withUserConfiguration(ProviderClientConfiguration.class, StayMapper.class, SearchApiAirbnb.class,
                        ru.tripmind.integration.searchapi.SearchApiHotels.class);
        runner.withPropertyValues("spring.profiles.active=demo", "tripmind.providers.mode=live")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(StayPort.class).isEmpty());
                });
        runner.withPropertyValues("spring.profiles.active=dev", "tripmind.providers.mode=live",
                        "SEARCHAPI_API_KEY=synthetic-airbnb-startup-token")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(2, context.getBeansOfType(StayPort.class).size());
                });
    }

    private void withPayload(String payload, Check assertion) throws Exception {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        var calls = new AtomicInteger();
        var query = new AtomicReference<Map<String, String>>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/api/v1/search", exchange -> {
                try (exchange) {
                    calls.incrementAndGet();
                    query.set(readQuery(exchange.getRequestURI().getRawQuery()));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            try {
                URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
                var http = new ProviderHttp(ProviderHttp.Source.SEARCH_API, base, "airbnb-fixture-only-authorization",
                        Duration.ofSeconds(2), Duration.ofSeconds(2), 32768, json, Clock.systemUTC(), true);
                assertion.check(new SearchApiAirbnb(new ProviderClients(http, null), new PlaceDirectory(json), new StayMapper()),
                        calls, query);
            } finally {
                server.stop(0);
            }
        }
    }

    private StayPort.Query query(String city, int adults) {
        return new StayPort.Query(city, "непроверенное имя", start, end, adults, StayPort.Type.APARTMENT, usd);
    }

    private static Map<String, String> readQuery(String query) {
        return Arrays.stream(query.split("&")).map(pair -> pair.split("=", 2)).collect(Collectors.toMap(
                piece -> URLDecoder.decode(piece[0], StandardCharsets.UTF_8),
                piece -> URLDecoder.decode(piece[1], StandardCharsets.UTF_8)));
    }

    @FunctionalInterface
    private interface Check {
        void check(SearchApiAirbnb adapter, AtomicInteger calls, AtomicReference<Map<String, String>> request);
    }
}
