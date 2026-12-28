package ru.tripmind.itinerary;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.integration.geoapify.GeoapifyPlaces;
import ru.tripmind.integration.geoapify.GeoapifyRouting;
import ru.tripmind.integration.openmeteo.OpenMeteoForecast;

/** Только адаптеры и локальная сборка карточки. Здесь нет транзакций или записей в БД. */
@Component
@Profile({"dev", "test"})
class WalkPlanner {
    private final WalkConfiguration.Providers providers;

    WalkPlanner(WalkConfiguration.Providers providers) {
        this.providers = providers;
    }

    Plan build(Input input) {
        List<Warning> warnings = new ArrayList<>();
        List<GeoapifyPlaces.Place> places;
        try {
            // Локальная копия E1 имеет фиксированный маршрут; live Places учитывает интересы.
            places = providers.places().find(input.destination(), providers.fixture() ? List.of() : input.interests(),
                    false);
            if (!providers.fixture() && input.interests().contains("спокойный темп")) {
                places = places.stream().limit(3).toList();
            }
            if (input.interests().contains("пляж") && !places.isEmpty() && places.stream()
                    .noneMatch(p -> p.categories().stream().anyMatch(c -> c.equals("beach") || c.startsWith("beach.")))) {
                warnings.add(new Warning("NO_BEACH", "PLACES", "Пляж не найден. Предлагаем прогулку по городу."));
            }
            if (places.isEmpty()) {
                warnings.add(new Warning("NO_WALK_STOPS", "PLACES", "Не найдено подходящих остановок."));
            }
        } catch (GeoapifyPlaces.Unavailable failure) {
            places = List.of();
            warnings.add(new Warning("PLACES_UNAVAILABLE", "PLACES", "Остановки прогулки сейчас недоступны."));
        }

        var stops = new ArrayList<Stop>();
        for (GeoapifyPlaces.Place place : places) {
            stops.add(new Stop(stops.size() + 1, place.placeId(), place.label(), place.position(), place.formatted()));
        }
        GeoapifyRouting.Route route = null;
        if (stops.size() >= 2) {
            try {
                route = providers.routing().walk(places.stream()
                        .map(p -> new GeoapifyRouting.Waypoint(p.longitude(), p.latitude())).toList()).orElse(null);
            } catch (GeoapifyPlaces.Unavailable ignored) {
                // Не строим прямые линии между местами и не оцениваем время по воздуху.
            }
            if (route == null) {
                warnings.add(new Warning("ROUTING_UNAVAILABLE", "ROUTING", "Маршрут недоступен, остановки сохранены."));
            }
        }

        List<OpenMeteoForecast.WeatherDay> weather = List.of();
        if (providers.weather().isPresent()) {
            var forecast = providers.weather().get().find(input.destination(), input.from(), input.through());
            weather = forecast.days();
            if (forecast.availability() == OpenMeteoForecast.Availability.UNAVAILABLE) {
                warnings.add(new Warning("WEATHER_UNAVAILABLE", "WEATHER", "Прогноз погоды сейчас недоступен."));
            }
        }
        return new Plan(List.copyOf(stops), route, weather, List.copyOf(warnings));
    }

    record Input(String destination, LocalDate from, LocalDate through, List<String> interests) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Stop(int index, String placeId, String name, List<Double> position, String description) {
    }

    record Warning(String code, String source, String message) {
    }

    record Plan(List<Stop> stops, GeoapifyRouting.Route route, List<OpenMeteoForecast.WeatherDay> weather,
                List<Warning> warnings) {
    }
}
