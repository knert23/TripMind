package ru.tripmind.itinerary;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import ru.tripmind.integration.geoapify.GeoapifyHttp;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.geoapify.GeoapifyRouting;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class CoastalWalkLiveIT {
    @Test
    @EnabledIfEnvironmentVariable(named = "TRIPMIND_LIVE_COAST", matches = "true")
    void liveBeach() throws Exception {
        var mapper = new JsonMapper();
        var http = new GeoapifyHttp(System.getenv("GEOAPIFY_API_KEY"), mapper);
        var planner = new WalkPlanner(new WalkConfiguration.Providers(
                new GeoapifyPlaces(new PlaceDirectory(mapper), http), new GeoapifyRouting(http, mapper),
                Optional.empty(), false));
        var plan = planner.build(new WalkPlanner.Input("TR:IST", LocalDate.now(), LocalDate.now().plusDays(7),
                List.of("пляж", "спокойный темп")));
        System.out.println("Coastal stops " + plan.stops().stream().map(WalkPlanner.Stop::name).toList());
        assertTrue(plan.warnings().isEmpty(), () -> plan.warnings().toString());
        assertEquals(3, plan.stops().stream().map(WalkPlanner.Stop::name).distinct().count());
        assertNotNull(plan.route());
        System.out.println("Coastal distance " + plan.route().distanceMeters());
    }
}
