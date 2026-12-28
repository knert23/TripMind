package ru.tripmind.integration.searchapi;

import java.time.LocalDate;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.config.ProviderClients;
import ru.tripmind.planning.place.PlaceDirectory;
import ru.tripmind.planning.port.StayPort;
import tools.jackson.databind.JsonNode;

/** Адаптер одного запроса Google Hotels. См. https://www.searchapi.io/docs/google-hotels-api. */
@Component
@Profile("!demo & !test")
@ConditionalOnProperty(prefix = "tripmind.providers", name = "mode", havingValue = "live")
public final class SearchApiHotels implements StayPort {
    private final HotelRequest transport;
    private final PlaceDirectory places;
    private final StayMapper mapper;

    @Autowired
    public SearchApiHotels(ProviderClients clients, PlaceDirectory places, StayMapper mapper) {
        this(clients.searchApi()::get, places, mapper);
    }

    SearchApiHotels(HotelRequest transport, PlaceDirectory places, StayMapper mapper) {
        this.transport = Objects.requireNonNull(transport);
        this.places = Objects.requireNonNull(places);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public List<Offer> find(Query query) {
        if (query == null || query.type() != Type.HOTEL || query.checkIn() == null || query.checkOut() == null
                || !query.checkOut().isAfter(query.checkIn()) || query.adults() < 1 || query.currency() == null) {
            throw new IllegalArgumentException("Укажите город, местные даты, гостей и валюту для поиска отеля.");
        }
        var city = places.find(query.cityId()).orElseThrow(() ->
                new IllegalArgumentException("Уточните город для поиска отеля."));
        var params = Map.of(
                "engine", "google_hotels",
                "property_type", "hotel",
                "q", city.name() + ", " + city.countryCode(),
                "check_in_date", query.checkIn().toString(),
                "check_out_date", query.checkOut().toString(),
                "adults", Integer.toString(query.adults()),
                "currency", query.currency().getCurrencyCode(),
                "hl", "ru");
        return read(transport.get(List.of("search"), params), query, params.get("q"));
    }

    private List<Offer> read(JsonNode body, Query query, String requestLocation) {
        if (body == null || !body.isObject() || body.hasNonNull("error")) {
            throw new HotelResponseException(HotelResponseException.Kind.INVALID_PAYLOAD);
        }
        JsonNode echo = body.path("search_parameters");
        if (!echo.isObject() || !echo.hasNonNull("check_in_date") || !echo.hasNonNull("check_out_date")
                || !echo.hasNonNull("currency")) {
            throw new HotelResponseException(HotelResponseException.Kind.INVALID_PAYLOAD);
        }
        if (!sameDate(echo.path("check_in_date"), query.checkIn())
                || !sameDate(echo.path("check_out_date"), query.checkOut())
                || !sameCurrency(echo.path("currency"), query.currency())
                || !optionalString(echo, "q", requestLocation)
                || !optionalString(echo, "engine", "google_hotels")
                || !optionalString(echo, "property_type", "hotel")
                || !sameAdults(echo, query.adults())) {
            throw new HotelResponseException(HotelResponseException.Kind.SEARCH_MISMATCH);
        }
        JsonNode properties = body.path("properties");
        JsonNode count = body.path("search_information").path("total_results");
        if (properties.isMissingNode() && count.isIntegralNumber() && count.canConvertToInt() && count.intValue() == 0) {
            return List.of();
        }
        if (!properties.isArray()) {
            throw new HotelResponseException(HotelResponseException.Kind.INVALID_PAYLOAD);
        }

        var results = new LinkedHashMap<String, Offer>();
        for (JsonNode property : properties) {
            mapper.hotelOffer(property, query).ifPresent(offer -> results.putIfAbsent(offer.sourceId(), offer));
        }
        return List.copyOf(results.values());
    }

    private static boolean optionalString(JsonNode node, String field, String expected) {
        return !node.has(field) || node.path(field).isString()
                && expected.equalsIgnoreCase(node.path(field).stringValue().strip());
    }

    private static boolean sameAdults(JsonNode metadata, int adults) {
        if (!metadata.has("adults")) return true;
        var value = metadata.path("adults");
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == adults
                || value.isString() && Integer.toString(adults).equals(value.stringValue().strip());
    }

    static boolean sameCurrency(JsonNode value, Currency expected) {
        return value.isString() && expected.getCurrencyCode().equalsIgnoreCase(value.stringValue().strip());
    }

    static boolean sameDate(JsonNode value, LocalDate expected) {
        if (!value.isString()) return false;
        try {
            // В документированном ответе встречаются и месяцы/дни без ведущего нуля.
            return expected.equals(LocalDate.parse(value.stringValue(),
                    java.time.format.DateTimeFormatter.ofPattern("uuuu-M-d", java.util.Locale.ROOT)
                            .withResolverStyle(java.time.format.ResolverStyle.STRICT)));
        } catch (java.time.format.DateTimeParseException invalid) {
            return false;
        }
    }

    @FunctionalInterface
    interface HotelRequest {
        JsonNode get(List<String> path, Map<String, String> query);
    }
}
