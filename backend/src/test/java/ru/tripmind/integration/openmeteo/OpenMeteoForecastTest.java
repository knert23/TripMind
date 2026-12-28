package ru.tripmind.integration.openmeteo;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;

class OpenMeteoForecastTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private static final String CITY = "TR:IST";

    @Test
    void e2UsesLocalCoordinatesAndOnlyPublishedTripDays() throws IOException {
        var directory = new PlaceDirectory(mapper);
        var requests = new CopyOnWriteArrayList<Map<String, String>>();
        var server = mock(exchange -> {
            requests.add(parse(exchange.getRequestURI().getRawQuery()));
            reply(exchange, 200, fixture());
        });
        try {
            var weather = application(directory, server, Duration.ofSeconds(2));
            var june = weather.find(CITY, date("2027-06-10"), date("2027-06-17"));
            assertEquals(OpenMeteoForecast.Availability.AVAILABLE, june.availability());
            assertEquals(List.of(
                    new OpenMeteoForecast.WeatherDay(date("2027-06-10"), new BigDecimal("18.2"), new BigDecimal("24.7"), 20),
                    new OpenMeteoForecast.WeatherDay(date("2027-06-11"), new BigDecimal("19.5"), new BigDecimal("25.4"), null),
                    new OpenMeteoForecast.WeatherDay(date("2027-06-12"), new BigDecimal("20.1"), new BigDecimal("28.6"), 0)),
                    june.days());
            var city = directory.find(CITY).orElseThrow();
            assertEquals(city.center().get(1).toString(), requests.getFirst().get("latitude"));
            assertEquals(city.center().get(0).toString(), requests.getFirst().get("longitude"));
            assertEquals("Europe/Istanbul", requests.getFirst().get("timezone"));
            assertEquals("temperature_2m_min,temperature_2m_max,precipitation_probability_max",
                    requests.getFirst().get("daily"));
            assertEquals("celsius", requests.getFirst().get("temperature_unit"));
            assertFalse(requests.getFirst().containsKey("start_date"));
            var july = weather.find(CITY, date("2027-07-01"), date("2027-07-03"));
            assertEquals(OpenMeteoForecast.Availability.NO_COVERAGE, july.availability());
            assertTrue(july.days().isEmpty());
            var oneDay = weather.find(CITY, date("2027-06-11"), date("2027-06-11"));
            assertEquals(List.of(date("2027-06-11")), oneDay.days().stream().map(OpenMeteoForecast.WeatherDay::date).toList());
            assertEquals(3, requests.size());
            assertTrue(weather.find("TR:UNCONFIRMED", date("2027-06-10"), date("2027-06-17")).days().isEmpty());
            assertTrue(weather.find(CITY, date("2027-06-17"), date("2027-06-10")).days().isEmpty());
            assertEquals(3, requests.size(), "Неопределённый город и неверные даты не уходят на сервер");
        } finally { server.stop(0); }
    }

    @Test
    void timeoutIsOptionalAndDoesNotEraseAlreadyBuiltTrip() throws IOException {
        var directory = new PlaceDirectory(mapper);
        var requests = new AtomicInteger();
        var server = mock(exchange -> {
            requests.incrementAndGet();
            try { Thread.sleep(350); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            reply(exchange, 200, fixture());
        });
        try {
            record PreparedPlan(String flight, String stay, List<String> stops) {}
            final var plan = new PreparedPlan("PC 387", "Отель", List.of("Айя-София", "Парк Гюльхане"));
            var result = application(directory, server, Duration.ofMillis(90))
                    .find(CITY, date("2027-06-10"), date("2027-06-17"));
            assertEquals(1, requests.get());
            assertEquals(OpenMeteoForecast.Availability.UNAVAILABLE, result.availability());
            assertTrue(result.days().isEmpty());
            assertEquals(new PreparedPlan("PC 387", "Отель", List.of("Айя-София", "Парк Гюльхане")), plan);
        } finally { server.stop(0); }
    }

    @Test
    void missingValuesAndMalformedOrRedirectedResponsesNeverBecomeZero() throws IOException {
        var directory = new PlaceDirectory(mapper);
        String incomplete = """
                {"timezone":"Europe/Istanbul","daily":{"time":["2027-06-10","2027-06-11","2027-06-12","2027-06-13"],
                 "temperature_2m_min":[null,11.5,20.0,10],"temperature_2m_max":[24,19,2,16],
                 "precipitation_probability_max":[50,900,10]}}
                """;
        var responses = new AtomicInteger();
        var redirect = new AtomicInteger();
        var server = mock(exchange -> {
            int code = responses.incrementAndGet();
            if (code == 1) reply(exchange, 200, incomplete);
            else if (code == 2) reply(exchange, 200, "{invalid");
            else if (code == 3) reply(exchange, 200, incomplete.replace("Europe/Istanbul", "UTC"));
            else {
                exchange.getResponseHeaders().add("Location", "/redirect");
                reply(exchange, 302, "{}");
            }
        });
        server.createContext("/redirect", exchange -> { redirect.incrementAndGet(); reply(exchange, 200, fixture()); });
        try {
            var adapter = application(directory, server, Duration.ofSeconds(2));
            var from = date("2027-06-10"); var until = date("2027-06-17");
            assertEquals(List.of(date("2027-06-11"), date("2027-06-13")), adapter.find(CITY, from, until).days()
                    .stream().peek(day -> assertNull(day.precipitationProbability())).map(OpenMeteoForecast.WeatherDay::date).toList());
            for (int i = 0; i < 3; i++) {
                var result = adapter.find(CITY, from, until);
                assertEquals(OpenMeteoForecast.Availability.UNAVAILABLE, result.availability());
                assertTrue(result.days().isEmpty());
            }
            assertEquals(0, redirect.get());
        } finally { server.stop(0); }
    }

    private OpenMeteoForecast application(PlaceDirectory directory, HttpServer mock, Duration timeout) {
        var origin = URI.create("http://127.0.0.1:" + mock.getAddress().getPort() + "/v1/forecast");
        return new OpenMeteoForecast(directory, new OpenMeteoHttp(origin, mapper, Duration.ofSeconds(1), timeout, true));
    }

    private static HttpServer mock(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/v1/forecast", handler);
        mock.start();
        return mock;
    }

    private static Map<String, String> parse(String query) {
        return Arrays.stream(query.split("&")).map(entry -> entry.split("=", 2))
                .collect(Collectors.toMap(e -> e[0], e -> URLDecoder.decode(e[1], StandardCharsets.UTF_8)));
    }

    private static LocalDate date(String value) { return LocalDate.parse(value); }

    private String fixture() throws IOException {
        try (var stream = getClass().getResourceAsStream("/openmeteo/e2.json")) {
            assertNotNull(stream);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void reply(HttpExchange exchange, int status, String value) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
