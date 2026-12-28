package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import ru.tripmind.integration.searchapi.GoogleFlights;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.FlightPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

class GoogleFlightsIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PC_TOKEN = "fixture-departure-pc387";
    private static final String XX_TOKEN = "fixture+departure/xx399==";
    private static final LocalDate OUT = LocalDate.parse("2027-06-10");
    private static final LocalDate BACK = LocalDate.parse("2027-06-17");
    private static final FlightPort.Query QUERY = new FlightPort.Query(List.of("VKO", "SVO", "DME", "ZIA"),
            List.of("SAW", "IST"), OUT, BACK, 2, Currency.getInstance("USD"));

    @Test
    void d2PairsWithOwnTokenAndOnlyTheReturnStepPrice() throws IOException {
        var outbound = fixture("flights-outbound");
        var pc = fixture("flights-return-pc387");
        var xx = fixture("flights-return-xx399");
        var xDeparture = option(outbound, 1).put("departure_token", XX_TOKEN);
        pc.putArray("selected_flights").add(option(outbound, 0).deepCopy());
        xx.putArray("selected_flights").add(xDeparture.deepCopy());
        var wrongOut = option(outbound, 0).deepCopy().put("departure_token", "wrong-date");
        setAirport(wrongOut, "departure_airport", "VKO", "2027-06-11", "04:00");
        outbound.withArray("other_flights").add(wrongOut);
        var wrongOutAirport = option(outbound, 0).deepCopy().put("departure_token", "wrong-airport");
        setAirport(wrongOutAirport, "arrival_airport", "AYT", "2027-06-10", "08:10");
        outbound.withArray("other_flights").add(wrongOutAirport);
        var wrongReturnAirport = option(pc, 0).deepCopy();
        setAirport(wrongReturnAirport, "arrival_airport", "AYT", "2027-06-18", "02:55");
        pc.withArray("other_flights").add(wrongReturnAirport);
        try (var stub = new Stub(query -> {
            String token = query.get("departure_token");
            return token == null ? outbound : PC_TOKEN.equals(token) ? pc : XX_TOKEN.equals(token) ? xx : JSON.createObjectNode();
        })) {
            var offers = stub.port.find(QUERY);
            assertEquals(List.of("NONE", PC_TOKEN, XX_TOKEN), stub.tokens());
            var context = Map.of("engine", "google_flights", "flight_type", "round_trip", "adults", "2",
                    "currency", "USD", "departure_id", "VKO,SVO,DME,ZIA", "arrival_id", "SAW,IST",
                    "outbound_date", "2027-06-10", "return_date", "2027-06-17");
            for (var request : stub.calls) {
                var map = new java.util.HashMap<>(request.query());
                map.remove("departure_token");
                assertEquals(context, map);
                assertEquals("Bearer " + Stub.TEST_KEY, request.authorization());
                assertFalse(request.rawQuery().contains(Stub.TEST_KEY));
                assertEquals("/api/v1/search", request.path());
            }
            assertEquals(List.of("PC 387/PC 386", "PC 387/PC 388", "XX 399/XX 400"),
                    offers.stream().map(o -> o.outbound().getFirst().number() + "/" + o.inbound().getFirst().number()).toList());
            assertEquals(List.of(new BigDecimal("771"), new BigDecimal("807"), new BigDecimal("820")),
                    offers.stream().map(o -> o.groupTotal().amount()).toList());
            var late = offers.getFirst().inbound().getFirst();
            assertEquals(LocalDateTime.parse("2027-06-17T22:40"), late.departureLocal());
            assertEquals(LocalDateTime.parse("2027-06-18T02:55"), late.arrivalLocal());
            assertEquals(ZoneId.of("Europe/Istanbul"), late.departureZone());
            assertEquals(ZoneId.of("Europe/Moscow"), late.arrivalZone());
            for (var o : offers) {
                assertFalse(o.toString().contains(PC_TOKEN));
                assertFalse(o.toString().contains(XX_TOKEN));
                assertEquals("Google Flights", o.source());
                assertEquals("USD", o.groupTotal().currency().getCurrencyCode());
            }
            assertEquals(3, offers.stream().map(FlightPort.Offer::sourceId).distinct().count());
        }
    }

    @Test
    void overnightOutboundGivesSixNightsAndWrongEchoCannotMakeAPair() throws IOException {
        var outbound = fixture("flights-outbound");
        setAirport(option(outbound, 0), "arrival_airport", "SAW", "2027-06-11", "00:10");
        var pc = fixture("flights-return-pc387");
        var xx = fixture("flights-return-xx399");
        // The request still uses XX's own token; echo with PC's outbound signals a provider mismatch.
        xx.putArray("selected_flights").add(option(outbound, 0).deepCopy());
        option(pc, 1).remove("price");
        try (var stub = new Stub(query -> {
            String token = query.get("departure_token");
            return token == null ? outbound : PC_TOKEN.equals(token) ? pc : xx;
        })) {
            var offers = stub.port.find(QUERY);
            assertEquals(List.of("NONE", PC_TOKEN, "fixture-departure-xx399"), stub.tokens());
            assertEquals(2, offers.size());
            assertEquals(6, ChronoUnit.DAYS.between(
                    offers.getFirst().outbound().getLast().arrivalLocal().toLocalDate(), BACK));
            assertNull(offers.get(1).groupTotal(), "missing return-step price cannot fall back to first step");
            assertTrue(offers.stream().allMatch(o -> "PC 387".equals(o.outbound().getFirst().number())));
        }
    }

    @Test
    void ambiguousTokenAndUntokenizedFlightNeverRequestAReturn() throws IOException {
        var outbound = fixture("flights-outbound");
        option(outbound, 1).put("departure_token", PC_TOKEN);
        try (var stub = new Stub(query -> outbound)) {
            assertEquals(List.of(), stub.port.find(QUERY));
            assertEquals(List.of("NONE"), stub.tokens());
            assertThrows(IllegalArgumentException.class, () -> stub.port.find(new FlightPort.Query(
                    QUERY.originAirports(), QUERY.destinationAirports(), OUT, BACK, 0, QUERY.currency())));
            assertEquals(List.of("NONE"), stub.tokens());
        }
    }

    @Test
    void d6FiveValidDeparturesCheckOnlyTwoTokensAndOnlyFailedStepIsRetried() throws IOException {
        var outbound = fixture("flights-outbound");
        var template = option(outbound, 0);
        for (int i = 3; i <= 5; i++) {
            outbound.withArray("best_flights").add(template.deepCopy().put("departure_token", "extra-" + i));
        }
        var pc = fixture("flights-return-pc387");
        var xx = fixture("flights-return-xx399");
        try (var stub = new Stub(request -> {
            String token = request.get("departure_token");
            if (token == null) return outbound;
            return PC_TOKEN.equals(token) ? pc : xx;
        })) {
            var coverage = stub.port.findWithCoverage(QUERY);
            assertFalse(coverage.incomplete());
            assertEquals(List.of("NONE", PC_TOKEN, "fixture-departure-xx399"), stub.tokens());
        }

        try (var error = new Stub(request -> {
            String token = request.get("departure_token");
            return token == null ? outbound : PC_TOKEN.equals(token) ? pc : null;
        })) {
            var fakeTime = new java.util.concurrent.atomic.AtomicLong();
            var budget = new ProviderCallBudget(Duration.ofSeconds(5), 1, Duration.ofMillis(20), fakeTime::get,
                    delay -> fakeTime.addAndGet(delay.toNanos()));
            var coverage = budget.inScope(() -> error.port.findWithCoverage(QUERY));
            assertTrue(coverage.incomplete());
            assertEquals(2, coverage.offers().size());
            assertEquals(List.of("NONE", PC_TOKEN, "fixture-departure-xx399", "fixture-departure-xx399"), error.tokens());
            assertTrue(coverage.offers().stream().allMatch(o -> "PC 387".equals(o.outbound().getFirst().number())));
        }
    }

    private static ObjectNode fixture(String name) throws IOException {
        try (var stream = GoogleFlightsIntegrationTest.class.getResourceAsStream("/providers/" + name + ".json")) {
            return (ObjectNode) JSON.readTree(Objects.requireNonNull(stream));
        }
    }

    private static ObjectNode option(ObjectNode fixture, int i) {
        return (ObjectNode) fixture.path("best_flights").get(i);
    }

    private static void setAirport(ObjectNode option, String key, String airport, String date, String time) {
        ((ObjectNode) option.path("flights").get(0).path(key))
                .put("id", airport).put("date", date).put("time", time);
    }

    private record Request(String path, String rawQuery, String authorization, Map<String, String> query) {}

    private static final class Stub implements AutoCloseable {
        private static final String TEST_KEY = "synthetic-t21-only-key";
        private final HttpServer server;
        private final FlightPort port;
        private final List<Request> calls = new CopyOnWriteArrayList<>();

        private Stub(Function<Map<String, String>, JsonNode> reply) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/search", exchange -> {
                try (exchange) {
                    var uri = exchange.getRequestURI();
                    var args = decode(uri.getRawQuery());
                    calls.add(new Request(uri.getPath(), uri.getRawQuery(),
                            exchange.getRequestHeaders().getFirst("Authorization"), args));
                    var value = reply.apply(args);
                    if (value == null) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    byte[] body = JSON.writeValueAsBytes(value);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            var http = new ProviderHttp(ProviderHttp.Source.SEARCH_API,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1"),
                    TEST_KEY, Duration.ofSeconds(2), Duration.ofSeconds(2), 100_000,
                    JSON, Clock.systemUTC(), true);
            port = new GoogleFlights(http, new PlaceDirectory(JSON));
            server.start();
        }

        private List<String> tokens() {
            return calls.stream().map(c -> c.query().getOrDefault("departure_token", "NONE")).toList();
        }

        private static Map<String, String> decode(String query) {
            var result = new java.util.HashMap<String, String>();
            for (String entry : query.split("&")) {
                var pair = entry.split("=", 2);
                result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
            }
            return Map.copyOf(result);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
