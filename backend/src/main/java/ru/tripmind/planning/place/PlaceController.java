package ru.tripmind.planning.place;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Публичные идентификаторы и подписи локального справочника; без базы и поставщиков. */
@RestController
public class PlaceController {
    private final PlaceDirectory directory;

    public PlaceController(PlaceDirectory directory) {
        this.directory = directory;
    }

    @GetMapping("/api/v1/places/cities")
    public Cities cities() {
        return new Cities(directory.allCities().stream()
                .map(city -> new CityLabel(city.id(), city.name(), city.countryCode())).toList());
    }

    public record Cities(List<CityLabel> cities) {}
    public record CityLabel(String id, String name, String countryCode) {}
}
