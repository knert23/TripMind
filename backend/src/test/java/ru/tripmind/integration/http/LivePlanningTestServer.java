package ru.tripmind.integration.http;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.integration.frankfurter.FrankfurterExchangeRates;
import ru.tripmind.integration.searchapi.GoogleFlights;
import ru.tripmind.integration.searchapi.SearchApiHotels;
import ru.tripmind.integration.searchapi.SearchApiAirbnb;
import ru.tripmind.planning.port.StayPort;
import ru.tripmind.integration.searchapi.StayMapper;
import ru.tripmind.planning.live.LivePlanningService;
import ru.tripmind.planning.money.BudgetPricing;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Штатные адаптеры на одном локальном сервере D2/D3; настоящий SearchAPI не задействован. */
public final class LivePlanningTestServer implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY = "synthetic-t23-only";
    private static final String PC_TOKEN = "fixture-departure-pc387";
    private static final String XX_TOKEN = "fixture-departure-xx399";
    private final HttpServer server;
    private final List<Map<String, String>> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger fxCalls = new AtomicInteger();
    private volatile boolean apartmentsUnavailable;
    private volatile ReplanEvidence replanEvidence = ReplanEvidence.ABSENT;
    private volatile Integer replanMorningPrice;

    public enum ReplanEvidence { ABSENT, MATCHING, WRONG_OUTBOUND, MISSING_GROUP }

    public LivePlanningTestServer(boolean overnightArrival) throws IOException {
        var outbound = fixture("flights-outbound");
        if (overnightArrival) {
            // Известная пересадка делает первое прибытие 10 июня, а последнее — 11 июня.
            // Если композиция использует первый прилёт, тест увидит неверную дату отеля.
            var flights = outbound.withArray("best_flights").get(0).withArray("flights");
            var connection = flights.get(0).deepCopy();
            var stop = (ObjectNode) flights.get(0).path("arrival_airport");
            stop.put("id", "AYT").put("date", "2027-06-10").put("time", "08:10");
            ((ObjectNode) connection).put("flight_number", "PC 901");
            ((ObjectNode) connection.path("departure_airport")).put("id", "AYT").put("time", "22:50");
            ((ObjectNode) connection.path("arrival_airport")).put("date", "2027-06-11").put("time", "00:10");
            flights.add(connection);
        }
        var pc = fixture("flights-return-pc387");
        var xx = fixture("flights-return-xx399");
        var hotels = fixture("hotels");
        var apartments = fixture("airbnb");
        // Для обоих допустимых периодов некоторые объявления должны быть явно не из этого поиска.
        var shiftedHotel = (ObjectNode) hotels.withArray("properties").get(3);
        shiftedHotel.put("check_in_date", "2027-06-12");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> {
            try (exchange) {
                var rawQuery = exchange.getRequestURI().getRawQuery();
                var params = decode(rawQuery);
                calls.add(params);
                if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || rawQuery.contains(KEY)) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                ObjectNode response;
                if ("google_flights".equals(params.get("engine"))) {
                    String token = params.get("departure_token");
                    response = token == null ? outbound : PC_TOKEN.equals(token) ? pc.deepCopy()
                            : XX_TOKEN.equals(token) ? xx : JSON.createObjectNode();
                    if (PC_TOKEN.equals(token) && replanEvidence != ReplanEvidence.ABSENT) {
                        var quoted = (ObjectNode) outbound.path("best_flights").path(0).deepCopy();
                        // Эхо содержит только сегменты; токен остаётся внутренним параметром запросов.
                        quoted.remove("departure_token");
                        if (replanEvidence == ReplanEvidence.WRONG_OUTBOUND) {
                            ((ObjectNode) quoted.path("flights").path(0)).put("flight_number", "PC 999");
                        }
                        response.putArray("selected_flights").add(quoted);
                        if (replanEvidence != ReplanEvidence.MISSING_GROUP) {
                            ((ObjectNode) response.path("search_parameters")).put("adults", params.get("adults"));
                        }
                        if (replanMorningPrice != null) {
                            ((ObjectNode) response.path("best_flights").path(1)).put("price", replanMorningPrice);
                        }
                    }
                    // Обратный рейс сначала вылетает из Стамбула 17-го, а пересадка
                    // 18-го. Дата последнего вылета не должна удлинять проживание.
                    if (overnightArrival && PC_TOKEN.equals(token)) {
                        var legs = response.withArray("best_flights").get(0).withArray("flights");
                        var connection = legs.get(0).deepCopy();
                        ((ObjectNode) legs.get(0).path("arrival_airport"))
                                .put("id", "AYT").put("date", "2027-06-18").put("time", "00:10");
                        ((ObjectNode) connection).put("flight_number", "PC 902");
                        ((ObjectNode) connection.path("departure_airport"))
                                .put("id", "AYT").put("date", "2027-06-18").put("time", "01:00");
                        legs.add(connection);
                    }
                } else if (List.of("google_hotels", "airbnb").contains(params.get("engine"))) {
                    if (apartmentsUnavailable && "airbnb".equals(params.get("engine"))) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    response = ("airbnb".equals(params.get("engine")) ? apartments : hotels).deepCopy();
                    ((ObjectNode) response.path("search_parameters")).put("check_in_date", params.get("check_in_date"))
                            .put("check_out_date", params.get("check_out_date"));
                } else {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] payload = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.createContext("/v2/rate", exchange -> {
            fxCalls.incrementAndGet();
            try (exchange) {
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.start();
    }

    public LivePlanningService service() throws IOException {
        var places = new PlaceDirectory(JSON);
        var client = new ProviderClients(http(ProviderHttp.Source.SEARCH_API, "/api/v1", KEY),
                http(ProviderHttp.Source.FRANKFURTER, "/v2", null));
        return new LivePlanningService(places, new GoogleFlights(client.searchApi(), places),
                Map.of(StayPort.Type.HOTEL, new SearchApiHotels(client, places, new StayMapper()),
                        StayPort.Type.APARTMENT, new SearchApiAirbnb(client, places, new StayMapper())),
                new BudgetPricing(new FrankfurterExchangeRates(client.frankfurter())), Clock.systemUTC());
    }

    public List<Map<String, String>> queries() { return List.copyOf(calls); }
    public int fxCalls() { return fxCalls.get(); }
    public void setApartmentsUnavailable(boolean value) { apartmentsUnavailable = value; }
    public void setReplanEvidence(ReplanEvidence value) { replanEvidence = value; }
    public void setReplanMorningPrice(Integer value) { replanMorningPrice = value; }

    private ProviderHttp http(ProviderHttp.Source source, String path, String key) {
        return new ProviderHttp(source, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path),
                key, Duration.ofSeconds(2), Duration.ofSeconds(2), 100_000, JSON, Clock.systemUTC(), true);
    }

    private static ObjectNode fixture(String name) throws IOException {
        try (var stream = LivePlanningTestServer.class.getResourceAsStream("/providers/" + name + ".json")) {
            return (ObjectNode) JSON.readTree(Objects.requireNonNull(stream));
        }
    }

    private static Map<String, String> decode(String query) {
        var params = new LinkedHashMap<String, String>();
        for (String entry : query.split("&")) {
            var pair = entry.split("=", 2);
            params.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return Map.copyOf(params);
    }

    @Override
    public void close() { server.stop(0); }
}
