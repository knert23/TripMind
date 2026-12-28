package ru.tripmind.itinerary;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.io.ClassPathResource;
import ru.tripmind.integration.geoapify.GeoapifyHttp;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.geoapify.GeoapifyRouting;
import ru.tripmind.integration.openmeteo.OpenMeteoForecast;
import ru.tripmind.integration.openmeteo.OpenMeteoHttp;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile({"dev", "test"})
class WalkConfiguration {
    @Bean
    Providers walkProviders(Environment configuration, PlaceDirectory cities, JsonMapper mapper) throws IOException {
        boolean onlineAllowed = !configuration.acceptsProfiles(Profiles.of("test"));
        boolean live = onlineAllowed && "live".equals(configuration.getProperty("TRIPMIND_ITINERARY_MODE", "fixture"));
        if (!live) {
            boolean brokenRouting = !onlineAllowed &&
                    configuration.getProperty("TRIPMIND_TEST_WALK_ROUTING_UNAVAILABLE", Boolean.class, false);
            GeoapifyPlaces.Query fixture = localE1(mapper, brokenRouting);
            return new Providers(new GeoapifyPlaces(cities, fixture), new GeoapifyRouting(fixture, mapper),
                    Optional.empty(), true);
        }
        var provider = new GeoapifyHttp(configuration.getProperty("GEOAPIFY_API_KEY"), mapper);
        Optional<OpenMeteoForecast> weather = configuration.getProperty("TRIPMIND_ITINERARY_WEATHER", Boolean.class, false)
                ? Optional.of(new OpenMeteoForecast(cities,
                        new OpenMeteoHttp(mapper, Duration.ofSeconds(2), Duration.ofSeconds(4)))) : Optional.empty();
        return new Providers(new GeoapifyPlaces(cities, provider), new GeoapifyRouting(provider, mapper), weather, false);
    }

    private GeoapifyPlaces.Query localE1(JsonMapper mapper, boolean brokenRouting) throws IOException {
        JsonNode e1;
        try (var file = new ClassPathResource("itinerary/e1.json").getInputStream()) {
            e1 = mapper.readTree(file);
        }
        String path = StreamSupport.stream(e1.path("stops").spliterator(), false)
                .map(p -> new GeoapifyRouting.Waypoint(p.get(0).doubleValue(), p.get(1).doubleValue()).asRoutingParameter())
                .collect(Collectors.joining("|"));
        var empty = mapper.createObjectNode().put("type", "FeatureCollection");
        empty.putArray("features");
        return (segments, params) -> {
            if (brokenRouting && segments.equals(List.of("v1", "routing"))) {
                throw new GeoapifyPlaces.Unavailable();
            }
            return fixtureResponse(segments, params, e1, path, empty);
        };
    }

    private static JsonNode fixtureResponse(List<String> segments, Map<String, String> params,
                                            JsonNode e1, String path, JsonNode empty) {
        if (segments.equals(List.of("v2", "places"))) {
            return switch (params.get("filter")) {
                case "circle:28.9766,41.0066,700" -> e1.path("first");
                case "circle:28.9811,41.0108,760" -> e1.path("second");
                default -> empty;
            };
        }
        return segments.equals(List.of("v1", "routing")) && path.equals(params.get("waypoints"))
                ? e1.path("routing") : empty;
    }

    record Providers(GeoapifyPlaces places, GeoapifyRouting routing, Optional<OpenMeteoForecast> weather,
                     boolean fixture) {
    }
}
