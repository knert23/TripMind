package ru.tripmind.planning.place;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlaceDirectoryTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void routesAndCountryCandidatesUseStableCityGroups() throws Exception {
        var places = new PlaceDirectory(mapper);
        var route = places.route("RU:MOW", "TR:IST").orElseThrow();
        assertEquals(List.of("SVO", "DME", "VKO", "ZIA"), route.origin().airportCodes());
        assertEquals(List.of("IST", "SAW"), route.destination().airportCodes());
        assertEquals(List.of(28.94966, 41.01384), route.destination().center());
        assertEquals("Europe/Istanbul", places.findByAirport("SAW").orElseThrow().timeZone());
        assertEquals("Europe/Moscow", places.findByAirport("ZIA").orElseThrow().timeZone());
        var choice = places.resolve("  ТУРЦИЯ ");
        assertEquals(PlaceDirectory.Match.SELECT_CITY, choice.match());
        assertEquals(List.of("TR:IST", "TR:AYT"), choice.candidates().stream().map(PlaceDirectory.City::id).toList());
        assertTrue(choice.directCity().isEmpty());
        assertEquals("TR:IST", places.resolve("İstanbul").directCity().orElseThrow().id());
        assertEquals("TR:AYT", places.route("RU:MOW", "TR:AYT").orElseThrow().destination().id());
        assertEquals(List.of("AYT"), places.find("TR:AYT").orElseThrow().airportCodes());
        assertEquals(PlaceDirectory.Match.UNKNOWN, places.resolve("Атлантида").match());
        assertTrue(places.find("TR:UNKNOWN").isEmpty());
        assertTrue(places.route("RU:MOW", "RU:MOW").isEmpty());
        assertTrue(places.leadingAlias("анталью на неделю").isPresent());
        assertTrue(places.leadingAlias("антальюкс").isEmpty());
    }

    @Test
    void vietnamRequiresCityChoiceAndPermCanBeDeparture() throws Exception {
        var places = new PlaceDirectory(mapper);
        var expected = List.of("VN:HAN", "VN:SGN", "VN:DAD", "VN:NHA");
        for (var alias : List.of("Вьетнам", "Вьетнама", "Вьетнаме", "Vietnam", "Việt Nam")) {
            var country = places.resolve(alias);
            assertEquals(PlaceDirectory.Match.SELECT_CITY, country.match(), alias);
            assertEquals(expected, country.candidates().stream().map(PlaceDirectory.City::id).toList());
            assertTrue(country.directCity().isEmpty());
        }
        assertEquals("вьетнам", places.leadingAlias("вьетнам на новый год один").orElseThrow());
        assertEquals("VN:SGN", places.resolve("Хошимине").directCity().orElseThrow().id());
        assertEquals("VN:DAD", places.resolve("Đà Nẵng").directCity().orElseThrow().id());
        assertEquals("VN:NHA", places.resolve("Нячанг").directCity().orElseThrow().id());
        assertEquals("VN:HAN", places.resolve("Hà Nội").directCity().orElseThrow().id());
        assertEquals("RU:PEE", places.resolve("Перми").directCity().orElseThrow().id());
        var route = places.route("RU:PEE", "VN:NHA").orElseThrow();
        assertEquals(List.of("PEE"), route.origin().airportCodes());
        assertEquals(List.of("CXR"), route.destination().airportCodes());
        assertEquals(List.of(109.19432, 12.24507), route.destination().center());
        assertEquals("Asia/Yekaterinburg", places.findByAirport("PEE").orElseThrow().timeZone());
        assertEquals("Asia/Ho_Chi_Minh", places.findByAirport("CXR").orElseThrow().timeZone());
        assertTrue(places.findByAirport("NHA").isEmpty());
    }

    @Test
    void dynamicCountriesAndCitiesRetainStableIdsAndRejectAirportConflicts() throws Exception {
        var places = new PlaceDirectory(mapper);
        places.registerCountry("FR", List.of("Франция", "France"));
        assertEquals(PlaceDirectory.Match.SELECT_CITY, places.resolve("France").match());
        assertTrue(places.resolve("France").candidates().isEmpty());
        assertEquals("FR", places.countryCode("Франция").orElseThrow());
        var city = places.registerVerified("FR", List.of("Франция", "France"), "FR:CDG", "Париж",
                List.of("Paris", "Парижа"), List.of("CDG"), "Europe/Paris", List.of(2.3488, 48.85341));
        assertEquals(city, places.findByAirport("CDG").orElseThrow());
        assertEquals(city, places.resolve("Парижа").directCity().orElseThrow());
        assertEquals(city, places.route("RU:MOW", "FR:CDG").orElseThrow().destination());
        assertTrue(places.mentions("хочу в Париж", city));
        assertEquals("париж", places.leadingAlias("Париж на неделю").orElseThrow());
        assertEquals(List.of(city), places.resolve("Франция").candidates());
        assertEquals(PlaceDirectory.Match.SELECT_CITY, places.resolve("France").match());
        assertThrows(IllegalArgumentException.class, () -> places.registerVerified("FR", List.of("France"),
                "FR:ORY", "Другой город", List.of(), List.of("CDG"), "Europe/Paris", List.of(2.1,48.1)));
        assertThrows(IllegalArgumentException.class, () -> places.registerVerified("FR", List.of("France"),
                "FR:CDG", "Подмена", List.of(), List.of("CDG"), "Europe/Paris", List.of(2.1,48.1)));
        assertThrows(IllegalArgumentException.class, () -> places.registerCountry("ZZ",List.of("Fake")));
        assertThrows(IllegalArgumentException.class, () -> places.registerCountry("FR",List.of("name@example.test")));
        assertTrue(places.find("FR:ORY").isEmpty());
        assertEquals(city, places.find("FR:CDG").orElseThrow());
    }

    @Test
    void extraCountryAndMultiwordCityNeedOnlyData() throws Exception {
        try (var source = getClass().getResourceAsStream("/places/v1.json")) {
            var data = mapper.readTree(source);
            ((ArrayNode) data.path("countries")).add(mapper.readTree("""
                    {"code":"DE","aliases":["Германия","Германию","Germany"]}"""));
            ((ArrayNode) data.path("cities")).add(mapper.readTree("""
                    {"id":"DE:BER","name":"Берлин","countryCode":"DE","airportCodes":["BER"],
                     "timeZone":"Europe/Berlin","center":[13.41,52.52],"aliases":["Берлин","Берлина","Berlin","Большой Берлин"]}
                    """));
            var places = PlaceDirectory.from(data);
            var route = places.route("RU:MOW", "DE:BER").orElseThrow();
            assertEquals(List.of("BER"), route.destination().airportCodes());
            assertEquals("большой берлин", places.leadingAlias("Большой Берлин на неделю").orElseThrow());
            assertEquals(PlaceDirectory.Match.SELECT_CITY, places.resolve("Германию").match());
            assertEquals("DE:BER", places.resolve("Berlin").directCity().orElseThrow().id());
        }
    }
}
