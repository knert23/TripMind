package ru.tripmind.itinerary;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.tripmind.identity.TripActor;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.geoapify.GeoapifyRouting;
import ru.tripmind.integration.openmeteo.OpenMeteoForecast;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WalkPlannerTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final WalkPlanner.Input E1 = new WalkPlanner.Input("TR:IST", LocalDate.parse("2027-06-10"),
            LocalDate.parse("2027-06-17"), List.of("история"));

    @Test
    void fixtureUsesExactSevenStopsAndSixOrderedPedestrianSegmentsWithoutWeather() throws Exception {
        var provider = new WalkConfiguration().walkProviders(new MockEnvironment(), new PlaceDirectory(JSON), JSON);
        var result = new WalkPlanner(provider).build(E1);
        assertEquals(7, result.stops().size());
        assertEquals(List.of("Обелиск Константина", "Голубая мечеть", "Немецкий фонтан", "Цистерна Базилика",
                "Айя-София", "Императорские ворота дворца Топкапы", "Парк Гюльхане"),
                result.stops().stream().map(WalkPlanner.Stop::name).toList());
        assertEquals(List.of(28.9748422, 41.0054052), result.stops().getFirst().position());
        assertEquals(6, result.route().legs().size());
        assertEquals(JSON.readTree("[28.974972,41.005354]"), result.route().geometry().at("/coordinates/0/0"));
        assertEquals(2410, result.route().distanceMeters());
        assertEquals(2372.87, result.route().walkingSeconds());
        assertTrue(result.weather().isEmpty());
        assertTrue(result.warnings().isEmpty());
    }

    @Test
    void badRoutingLeavesStopsAndOptionalWeatherFailureDoesNotEraseThem() throws Exception {
        var cities = new PlaceDirectory(JSON);
        var fixture = new WalkConfiguration().walkProviders(new MockEnvironment(), cities, JSON);
        var broken = new GeoapifyRouting((path, query) -> { throw new GeoapifyPlaces.Unavailable(); }, JSON);
        var badWeather = new OpenMeteoForecast(cities, query -> { throw new OpenMeteoForecast.Unavailable(); });
        var plan = new WalkPlanner(new WalkConfiguration.Providers(fixture.places(), broken,
                Optional.of(badWeather), true)).build(E1);
        assertEquals(7, plan.stops().size());
        assertNull(plan.route());
        assertTrue(plan.weather().isEmpty());
        assertEquals(List.of("ROUTING_UNAVAILABLE", "WEATHER_UNAVAILABLE"),
                plan.warnings().stream().map(WalkPlanner.Warning::code).toList());
    }

    @Test
    void singleStopDoesNotCallRouting() throws Exception {
        var cities = new PlaceDirectory(JSON);
        var single = new GeoapifyPlaces(cities, (path, query) -> JSON.readTree("""
                {"features":[{"properties":{"name":"Örme Dikilitaş","place_id":"one","lon":28.97,"lat":41.01}}]}
                """));
        var routing = new GeoapifyRouting((path, query) -> fail("Routing invoked for a single stop"), JSON);
        var plan = new WalkPlanner(new WalkConfiguration.Providers(single, routing, Optional.empty(), true)).build(E1);
        assertEquals(1, plan.stops().size());
        assertNull(plan.route());
    }

    @Test
    void cachedRouteDoesNotInvokePlannerAgain() {
        var store = mock(WalkStore.class);
        var planner = mock(WalkPlanner.class);
        var service = new WalkService(store, planner);
        var actor = new TripActor.Account(UUID.randomUUID());
        UUID search = UUID.randomUUID(), option = UUID.randomUUID();
        var plan = new WalkPlanner.Plan(List.of(), null, List.of(), List.of());
        var stored = JSON.createObjectNode().put("id", "stored-walk");
        when(store.read(actor, search, option)).thenReturn(new WalkStore.Ready(null, E1),
                new WalkStore.Ready(null, E1), new WalkStore.Ready(stored, null));
        when(planner.build(E1)).thenReturn(plan);
        when(store.persist(actor, search, option, plan)).thenReturn(new WalkStore.Saved(stored, true));
        assertTrue(service.createOrRead(actor, search, option).created());
        assertFalse(service.createOrRead(actor, search, option).created());
        verify(planner).build(E1);
        verify(store).persist(actor, search, option, plan);
    }
}
