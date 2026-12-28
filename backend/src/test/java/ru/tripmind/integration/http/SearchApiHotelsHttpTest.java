package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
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
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.integration.searchapi.HotelResponseException;
import ru.tripmind.integration.searchapi.SearchApiHotels;
import ru.tripmind.integration.searchapi.StayMapper;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class SearchApiHotelsHttpTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final LocalDate checkIn = LocalDate.of(2027, 6, 10);
    private final LocalDate checkOut = LocalDate.of(2027, 6, 17);
    private final Currency usd = Currency.getInstance("USD");

    @Test
    void googleHotelsFetchesOnlyCanonicalCityAndKeepsVerifiableWholeStayPrices() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<Map<String, String>> query = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        try (var fixture = getClass().getResourceAsStream("/providers/hotels.json");
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            assertNotNull(fixture);
            byte[] payload = fixture.readAllBytes();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                try (exchange) {
                    calls.incrementAndGet();
                    path.set(exchange.getRequestURI().getPath());
                    query.set(readQuery(exchange.getRequestURI().getRawQuery()));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                }
            });
            server.start();
            try {
                var adapter = adapter(server);
                assertThrows(IllegalArgumentException.class, () -> adapter.find(query("TR:UNKNOWN", StayPort.Type.HOTEL)));
                assertThrows(IllegalArgumentException.class, () -> adapter.find(query("TR:IST", StayPort.Type.APARTMENT)));
                assertEquals(0, calls.get());

                var found = adapter.find(query("TR:IST", StayPort.Type.HOTEL));
                assertEquals(1, calls.get());
                assertEquals("/api/v1/search", path.get());
                assertEquals(Map.of("engine", "google_hotels", "property_type", "hotel", "q", "Стамбул, TR",
                        "check_in_date", "2027-06-10", "check_out_date", "2027-06-17", "adults", "2",
                        "currency", "USD", "hl", "ru"), query.get());
                assertEquals(java.util.List.of("fixture-hotel-a1", "fixture-hotel-a2", "fixture-hotel-unrated"),
                        found.stream().map(StayPort.Offer::sourceId).toList());
                assertEquals("179", found.get(0).stayTotal().amount().toPlainString());
                assertEquals("281", found.get(1).stayTotal().amount().toPlainString());
                for (var offer : found) {
                    assertEquals(usd, offer.stayTotal().currency());
                    assertEquals(7, ChronoUnit.DAYS.between(offer.checkIn(), offer.checkOut()));
                    assertEquals("Google Hotels", offer.source());
                    assertEquals(StayPort.Type.HOTEL, offer.type());
                }
                assertEquals("4.2", StayMapper.hotelRatingLabel(found.get(0).rating()));
                assertNull(found.getLast().rating());
                assertEquals("Нет оценки", StayMapper.hotelRatingLabel(found.getLast().rating()));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void staleSearchResponseCannotBePresentedAsPriceForTheRequestedStay() throws Exception {
        byte[] mismatched = """
                {"search_parameters":{"check_in_date":"2027-6-11","check_out_date":"2027-6-17","currency":"USD","adults":"2"},
                 "properties":[{"type":"hotel","property_token":"fixture-wrong","name":"Wrong dates",
                                "total_price":{"extracted_price":179}}]}
                """.getBytes(StandardCharsets.UTF_8);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, mismatched.length);
                exchange.getResponseBody().write(mismatched);
            }
        });
        server.start();
        try {
            var rejected = assertThrows(HotelResponseException.class, () -> adapter(server).find(query("TR:IST", StayPort.Type.HOTEL)));
            assertEquals(HotelResponseException.Kind.SEARCH_MISMATCH, rejected.kind());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wiringIsExplicitlyLiveAndHasNoStartupRequests() throws Exception {
        var places = new PlaceDirectory(json);
        var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(JsonMapper.class, () -> json)
                .withBean(PlaceDirectory.class, () -> places)
                .withUserConfiguration(ru.tripmind.config.ProviderClientConfiguration.class,
                        StayMapper.class, SearchApiHotels.class);
        runner.withPropertyValues("spring.profiles.active=demo", "tripmind.providers.mode=live")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(SearchApiHotels.class).isEmpty());
                });
        runner.withPropertyValues("spring.profiles.active=dev", "tripmind.providers.mode=live",
                        "SEARCHAPI_API_KEY=synthetic-hotel-startup-token")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertNotNull(context.getBean(SearchApiHotels.class));
                });
    }

    private SearchApiHotels adapter(HttpServer server) throws Exception {
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1");
        var http = new ProviderHttp(ProviderHttp.Source.SEARCH_API, base, "hotel-test-fixture-auth",
                Duration.ofSeconds(2), Duration.ofSeconds(2), 16384, json, Clock.systemUTC(), true);
        return new SearchApiHotels(new ProviderClients(http, null), new PlaceDirectory(json), new StayMapper());
    }

    private StayPort.Query query(String city, StayPort.Type type) {
        return new StayPort.Query(city, "имя из запроса не должно попасть к поставщику", checkIn, checkOut, 2, type, usd);
    }

    private static Map<String, String> readQuery(String query) {
        return Arrays.stream(query.split("&")).map(pair -> pair.split("=", 2)).collect(Collectors.toMap(
                piece -> URLDecoder.decode(piece[0], StandardCharsets.UTF_8),
                piece -> URLDecoder.decode(piece[1], StandardCharsets.UTF_8)));
    }
}
