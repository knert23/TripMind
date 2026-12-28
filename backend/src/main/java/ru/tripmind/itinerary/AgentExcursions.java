package ru.tripmind.itinerary;

import java.time.LocalDate;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import ru.tripmind.integration.geoapify.GeoapifyRouting;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
@Profile({"dev","test"})
public class AgentExcursions {
    private final WalkConfiguration.Providers providers;
    private final JsonMapper mapper;
    AgentExcursions(WalkConfiguration.Providers providers, JsonMapper mapper) {
        this.providers=providers;
        this.mapper=mapper;
    }

    public JsonNode run(String tool, JsonNode draft, int count) {
        var city=draft.path("destinationCityId").asString();
        var result=mapper.createObjectNode().put("demo",providers.fixture());
        if (providers.fixture() && !"TR:IST".equals(city)) return result.put("warning","Пример доступен для Стамбула.");
        if ("get_weather".equals(tool)) {
            var start=LocalDate.parse(draft.path("outboundDate").asString());
            var end=LocalDate.parse(draft.path("returnDate").asString());
            var days=providers.weather().orElseThrow().find(city,start,end).days();
            if (days.isEmpty()) return result.put("warning","Для этих дат прогноз пока недоступен.");
            return result.set("weather",mapper.valueToTree(days));
        }
        var interests=draft.path("interests").values().stream().map(v -> v.asString()).toList();
        var places=providers.places().find(city,providers.fixture()?List.of():interests,false).stream().limit(count).toList();
        var stops=result.putArray("stops");
        for (var p:places) stops.addObject().put("index",stops.size()).put("placeId",p.placeId())
                .put("name",p.label()).put("description",p.formatted()).set("position",mapper.valueToTree(p.position()));
        if (places.isEmpty()) return result.put("warning","Подходящие места не найдены.");
        if ("build_route".equals(tool)) {
            try {
                if (places.size()<2) throw new IllegalStateException();
                var route=providers.routing().walk(places.stream()
                        .map(p->new GeoapifyRouting.Waypoint(p.longitude(),p.latitude())).toList()).orElseThrow();
                result.put("distanceMeters",route.distanceMeters()).put("walkingSeconds",route.walkingSeconds())
                        .set("geometry",route.geometry());
            } catch (RuntimeException unavailable) {
                result.put("warning","Линия прогулки недоступна. Список мест сохранён.");
            }
        }
        return result;
    }
}
