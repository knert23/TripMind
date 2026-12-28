package ru.tripmind.integration.geoapify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/** Geoapify принимает waypoints как lat,lon, но возвращает GeoJSON lon,lat. */
public final class GeoapifyRouting {
    private static final int MAX_POINTS = 25_000;
    private static final int MAX_STOPS = 7;
    private final GeoapifyPlaces.Query query;
    private final JsonMapper mapper;

    public GeoapifyRouting(GeoapifyPlaces.Query query, JsonMapper mapper) {
        this.query = Objects.requireNonNull(query);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public record Waypoint(double longitude, double latitude) {
        public Waypoint {
            if (!Double.isFinite(longitude) || Math.abs(longitude) > 180
                    || !Double.isFinite(latitude) || Math.abs(latitude) > 90) {
                throw new IllegalArgumentException("Недопустимая координата остановки.");
            }
        }

        public String asRoutingParameter() {
            return latitude + "," + longitude;
        }
    }

    public record Leg(int fromIndex, int toIndex, double distanceMeters, double walkingSeconds) {
    }

    public record Route(JsonNode geometry, double distanceMeters, double walkingSeconds, List<Leg> legs) {
        public Route {
            legs = List.copyOf(legs);
        }
    }

    public Optional<Route> walk(List<Waypoint> stops) {
        if (stops.size() < 2) {
            return Optional.empty();
        }
        if (stops.size() > MAX_STOPS) {
            throw new IllegalArgumentException("Слишком много остановок.");
        }
        String waypoints = stops.stream().map(Waypoint::asRoutingParameter).collect(Collectors.joining("|"));
        JsonNode response = query.get(List.of("v1", "routing"), Map.of(
                "mode", "walk", "waypoints", waypoints, "units", "metric", "format", "geojson"));
        if (response == null || !response.path("features").isArray() || response.path("features").isEmpty()) {
            return Optional.empty();
        }
        JsonNode feature = response.path("features").path(0);
        JsonNode properties = feature.path("properties");
        if (properties.has("mode") && !"walk".equals(properties.path("mode").asString(""))) {
            return Optional.empty();
        }
        int count = stops.size() - 1;
        JsonNode legs = properties.path("legs");
        if (!legs.isArray() || legs.size() != count) {
            return Optional.empty();
        }
        var values = new ArrayList<Leg>();
        for (JsonNode leg : legs) {
            Double distance = positive(leg.path("distance")), time = positive(leg.path("time"));
            if (distance == null || time == null) {
                return Optional.empty();
            }
            values.add(new Leg(values.size() + 1, values.size() + 2, distance, time));
        }
        Double length = positive(properties.path("distance")), seconds = positive(properties.path("time"));
        if (length == null || seconds == null) {
            return Optional.empty();
        }

        JsonNode geometry = feature.path("geometry");
        JsonNode coordinates = geometry.path("coordinates");
        String type = geometry.path("type").asString("");
        ArrayNode route = mapper.createArrayNode();
        if ("MultiLineString".equals(type) && coordinates.isArray() && coordinates.size() == count) {
            int points = 0;
            for (JsonNode segment : coordinates) {
                if (!line(segment) || (points += segment.size()) > MAX_POINTS) {
                    return Optional.empty();
                }
                route.add(segment.deepCopy());
            }
        } else if ("LineString".equals(type) && count == 1 && line(coordinates) && coordinates.size() <= MAX_POINTS) {
            route.addAll((ArrayNode) coordinates.deepCopy());
        } else {
            return Optional.empty();
        }
        // Сохраняем расстояние всего маршрута от поставщика, не сумму округлённых участков.
        return Optional.of(new Route(mapper.createObjectNode().put("type", type).set("coordinates", route),
                length, seconds, values));
    }

    private static boolean line(JsonNode line) {
        if (!line.isArray() || line.size() < 2) {
            return false;
        }
        for (JsonNode position : line) {
            if (!position.isArray() || position.size() != 2 || !degree(position.get(0), 180)
                    || !degree(position.get(1), 90)) {
                return false;
            }
        }
        return true;
    }

    private static boolean degree(JsonNode value, int limit) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) && Math.abs(value.doubleValue()) <= limit;
    }

    private static Double positive(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.doubleValue()) && value.doubleValue() > 0
                ? value.doubleValue() : null;
    }
}
