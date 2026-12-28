package ru.tripmind.integration.geoapify;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import ru.tripmind.planning.place.PlaceDirectory;

class GeoapifyPlacesTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void actualSourceWithLocalHttpHasSevenOrderedStopsAndOnlyReportedHours() throws IOException {
        var directory = new PlaceDirectory(mapper);
        var requests = new CopyOnWriteArrayList<Call>();
        JsonNode e1 = fixture();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/places", exchange -> {
            var captured = record(exchange, requests);
            String filter = captured.params().get("filter");
            if ("circle:28.9766,41.0066,700".equals(filter)) respond(exchange, 200, e1.path("first"));
            else if ("circle:28.9811,41.0108,760".equals(filter)) respond(exchange, 200, e1.path("second"));
            else respond(exchange, 400, null);
        });
        server.createContext("/v2/place-details", exchange -> {
            var captured = record(exchange, requests);
            String id = captured.params().get("id");
            if (id.equals(e1.path("unavailableId").stringValue())) respond(exchange, 503, null);
            else {
                JsonNode data = e1.path("details").path(id);
                respond(exchange, 200, data.isMissingNode() ? mapper.createObjectNode().putArray("features") : data);
            }
        });
        server.start();
        try {
            var adapter = new GeoapifyPlaces(directory, transport(server));
            var places = adapter.find("TR:IST", List.of(), true);
            assertEquals(List.of("Обелиск Константина", "Голубая мечеть", "Немецкий фонтан", "Цистерна Базилика",
                            "Айя-София", "Императорские ворота дворца Топкапы", "Парк Гюльхане"),
                    places.stream().map(GeoapifyPlaces.Place::label).toList());
            assertEquals(7, places.stream().map(GeoapifyPlaces.Place::placeId).distinct().count());
            assertEquals(List.of(28.9748422, 41.0054052), places.getFirst().position());
            assertEquals(List.of(28.9809017, 41.0130256), places.getLast().position());
            assertNull(places.getFirst().openingHours());
            assertNull(places.get(2).openingHours()); // 503 only affects optional hours
            assertEquals("Mo-Su 08:30-12:15, 14:00-16:45, 17:45-18:30", places.get(1).openingHours());
            assertEquals("Tu 10:00-11:00", places.get(5).openingHours()); // synthetic Details fixture
            assertTrue(places.getLast().categories().contains("leisure.park"));
            assertEquals(7, requests.size());
            assertEquals(List.of("/v2/places", "/v2/places"), requests.subList(0, 2).stream().map(Call::path).toList());
            assertEquals("proximity:28.9766,41.0066", requests.getFirst().params().get("bias"));
            assertTrue(requests.subList(2, 7).stream().allMatch(c ->
                    "/v2/place-details".equals(c.path) && "details".equals(c.params.get("features"))));
            assertFalse(requests.stream().anyMatch(c -> c.params.containsKey("apiKey")));

            requests.clear();
            var interested = adapter.find("TR:IST", List.of("природа и парки"), false);
            assertEquals("Парк Гюльхане", interested.getFirst().label());
            assertEquals(7, interested.size());
            assertEquals(2, requests.size(), "Details не вызывается без запроса часов");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyAndIncompletePayloadsAreSafeAndDirectorySuppliesCoordinates() throws IOException {
        var directory = new PlaceDirectory(mapper);
        var events = new CopyOnWriteArrayList<Map<String, String>>();
        JsonNode incomplete = fixture().path("incomplete");
        var adapter = new GeoapifyPlaces(directory, (path, params) -> {
            events.add(params);
            return incomplete;
        });
        assertTrue(adapter.find("TR:UNKNOWN", List.of(), false).isEmpty());
        assertTrue(events.isEmpty());
        var secondary = adapter.find("TR:AYT", List.of("музеи"), false);
        assertEquals(1, secondary.size());
        assertEquals(List.of(30.7, 36.9), secondary.getFirst().position());
        assertNull(secondary.getFirst().openingHours());
        assertNull(secondary.getFirst().formatted());
        assertEquals(List.of(), secondary.getFirst().categories());
        var city = directory.find("TR:AYT").orElseThrow();
        assertEquals("circle:" + city.center().get(0) + "," + city.center().get(1) + ",1000",
                events.getFirst().get("filter"));
        assertTrue(events.getFirst().get("categories").contains("entertainment.museum"));

        var empty = new GeoapifyPlaces(directory, (path, params) -> mapper.createObjectNode());
        assertEquals(List.of(), empty.find("TR:IST", List.of(), true));
        var failing = new GeoapifyPlaces(directory, (path, params) -> { throw new GeoapifyPlaces.Unavailable(); });
        assertThrows(GeoapifyPlaces.Unavailable.class, () -> failing.find("TR:IST", List.of(), true));
    }

    private JsonNode fixture() throws IOException {
        try (var stream = getClass().getResourceAsStream("/geoapify/e1.json")) {
            assertNotNull(stream);
            return mapper.readTree(stream);
        }
    }

    private GeoapifyPlaces.Query transport(HttpServer server) {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return (path, parameters) -> {
            String query = parameters.entrySet().stream().map(e ->
                    URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
            URI loopback = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"
                    + String.join("/", path) + "?" + query);
            try {
                var response = client.send(HttpRequest.newBuilder(loopback).timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) throw new GeoapifyPlaces.Unavailable();
                return mapper.readTree(response.body());
            } catch (IOException error) {
                throw new GeoapifyPlaces.Unavailable();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new GeoapifyPlaces.Unavailable();
            }
        };
    }

    private record Call(String path, Map<String, String> params) {}

    private static Call record(HttpExchange exchange, List<Call> calls) {
        var params = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
        var request = new Call(exchange.getRequestURI().getPath(), params);
        calls.add(request);
        return request;
    }

    private static void respond(HttpExchange exchange, int status, JsonNode json) throws IOException {
        try (exchange) {
            byte[] data = (json == null ? "{}" : json.toString()).getBytes(StandardCharsets.UTF_8);
            if (json != null && json.isArray()) data = ("{\"features\":" + json + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, data.length);
            exchange.getResponseBody().write(data);
        }
    }
}
