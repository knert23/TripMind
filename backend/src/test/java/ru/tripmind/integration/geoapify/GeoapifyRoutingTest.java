package ru.tripmind.integration.geoapify;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class GeoapifyRoutingTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final GeoapifyRouting.Waypoint FROM = new GeoapifyRouting.Waypoint(28.97, 41.01);
    private static final GeoapifyRouting.Waypoint TO = new GeoapifyRouting.Waypoint(28.98, 41.02);

    @Test
    void walkingRequestAndResponseUseDifferentCoordinateOrder() {
        AtomicInteger calls = new AtomicInteger();
        var routing = new GeoapifyRouting((path, query) -> {
            calls.incrementAndGet();
            assertEquals(List.of("v1", "routing"), path);
            assertEquals(Map.of("mode", "walk", "units", "metric", "format", "geojson",
                    "waypoints", "41.01,28.97|41.02,28.98"), query);
            return JSON.readTree("""
                {"features":[{"properties":{"mode":"walk","distance":2410,"time":2372.87,
                "legs":[{"distance":2407,"time":2372.868}]}, "geometry":{"type":"LineString",
                "coordinates":[[28.97,41.01],[28.98,41.02]],"bbox":[0,0,1,1]}}]}
                """);
        }, JSON);
        assertTrue(routing.walk(List.of(FROM)).isEmpty());
        assertEquals(0, calls.get());
        var route = routing.walk(List.of(FROM, TO)).orElseThrow();
        assertEquals(1, calls.get());
        assertEquals(2410, route.distanceMeters());
        assertEquals(2372.87, route.walkingSeconds());
        assertEquals(2407, route.legs().getFirst().distanceMeters());
        assertEquals(JSON.readTree("""
                {"type":"LineString","coordinates":[[28.97,41.01],[28.98,41.02]]}
                """), route.geometry());
    }

    @Test
    void missingLegsWrongModeAndBadCoordinatesNeverCreateFallbackGeometry() {
        String valid = """
            {"features":[{"properties":{"mode":"walk","distance":221,"time":81,
            "legs":[{"distance":221,"time":81}]}, "geometry":{"type":"MultiLineString",
            "coordinates":[[[28.97,41.01],[28.98,41.02]]]}}]}
            """;
        for (String invalid : List.of(valid.replace("walk", "drive"), valid.replace("41.02", "91.02"),
                valid.replace("{\"distance\":221,\"time\":81}", ""), valid.replace("\"time\":81", "\"time\":0"))) {
            var routes = new GeoapifyRouting((path, query) -> JSON.readTree(invalid), JSON);
            assertTrue(routes.walk(List.of(FROM, TO)).isEmpty());
        }
    }
}
