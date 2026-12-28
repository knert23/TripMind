package ru.tripmind.planning.place;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import javax.sql.DataSource;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TRIPMIND_RUN_REGISTRY_DB_TESTS", matches = "1")
class PlaceRegistryPostgresTest {
    @Autowired PlaceDirectory registry;
    @Autowired DataSource dataSource;
    @Autowired JsonMapper mapper;
    @LocalServerPort int port;

    @Test
    void registrationSurvivesNewDirectoryAndCountryWithoutCityIsDistinct() throws Exception {
        registry.registerCountry("FR",List.of("Франция","France"));
        var registered = registry.registerVerified("FR", List.of("Франция", "France"), "FR:CDG", "Париж",
                List.of("Paris", "Парижа"), List.of("CDG"), "Europe/Paris", List.of(2.3488, 48.85341));
        registry.registerCountry("JP", List.of("Япония", "Japan"));
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/v1/places/cities")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var labels = mapper.readTree(response.body()).path("cities");
        assertTrue(java.util.stream.StreamSupport.stream(labels.spliterator(), false)
                .anyMatch(n -> n.path("id").asString().equals(registered.id())
                        && n.path("name").asString().equals(registered.name()) && n.size() == 3));
        try (var base = getClass().getResourceAsStream("/places/v1.json")) {
            var restored = new PlaceDirectory(mapper, mapper.readTree(base), dataSource);
            assertEquals(registered, restored.find("FR:CDG").orElseThrow());
            assertEquals(registered, restored.findByAirport("CDG").orElseThrow());
            assertEquals(registered, restored.route("RU:MOW", "FR:CDG").orElseThrow().destination());
            assertEquals("Париж", restored.resolve("Парижа").directCity().orElseThrow().name());
            assertEquals(PlaceDirectory.Match.SELECT_CITY, restored.resolve("France").match());
            assertEquals(PlaceDirectory.Match.SELECT_CITY, restored.resolve("Japan").match());
            assertTrue(restored.resolve("Japan").candidates().isEmpty());
            assertEquals("JP", restored.countryCode("Japan").orElseThrow());
            assertTrue(restored.find("VN:HAN").isPresent());
        }
    }
}
