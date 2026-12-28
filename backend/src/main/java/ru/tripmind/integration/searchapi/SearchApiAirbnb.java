package ru.tripmind.integration.searchapi;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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

/** Адаптер поиска целых квартир: https://www.searchapi.io/docs/airbnb-api. */
@Component
@Profile("!demo & !test")
@ConditionalOnProperty(prefix = "tripmind.providers", name = "mode", havingValue = "live")
public final class SearchApiAirbnb implements StayPort {
    private static final DateTimeFormatter LOCAL_DATE = DateTimeFormatter.ofPattern("uuuu-M-d", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private final PlaceDirectory places;
    private final StayMapper mapper;
    private final ApartmentRequest transport;

    @Autowired
    public SearchApiAirbnb(ProviderClients clients, PlaceDirectory places, StayMapper mapper) {
        this(clients.searchApi()::get, places, mapper);
    }

    SearchApiAirbnb(ApartmentRequest transport, PlaceDirectory places, StayMapper mapper) {
        this.transport = Objects.requireNonNull(transport);
        this.places = Objects.requireNonNull(places);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public List<Offer> find(Query query) {
        if (query == null || query.type() != Type.APARTMENT || query.checkIn() == null || query.checkOut() == null
                || !query.checkOut().isAfter(query.checkIn()) || query.adults() < 1 || query.adults() > 16
                || query.currency() == null) {
            throw new IllegalArgumentException("Укажите город, даты, валюту и от 1 до 16 взрослых для Airbnb.");
        }
        var city = places.find(query.cityId()).orElseThrow(() ->
                new IllegalArgumentException("Уточните город для поиска квартиры."));
        String location = city.name() + ", " + city.countryCode();
        var params = Map.of(
                "engine", "airbnb",
                "q", location,
                "check_in_date", query.checkIn().toString(),
                "check_out_date", query.checkOut().toString(),
                "adults", Integer.toString(query.adults()),
                "currency", query.currency().getCurrencyCode(),
                "type_of_place", "entire_home",
                "property_types", "apartment",
                "include_taxes", "true",
                "airbnb_domain", "airbnb.com");
        var body = transport.get(List.of("search"), params);
        if (!AirbnbDiagnostics.enabled()) return read(body, query, location);
        var rows = body == null ? null : body.path("properties");
        int count = rows != null && rows.isArray() ? rows.size() : -1;
        try {
            var offers = read(body, query, location);
            // read() accepts a missing properties array only with explicit total_results=0.
            AirbnbDiagnostics.response(Math.max(0, count), offers.size(),
                    offers.stream().filter(offer -> offer.stayTotal() != null).count());
            return offers;
        } catch (AirbnbResponseException invalid) {
            AirbnbDiagnostics.rejected(count);
            throw invalid;
        }
    }

    private List<Offer> read(JsonNode body, Query query, String location) {
        if (body == null || !body.isObject() || body.hasNonNull("error")) {
            throw new AirbnbResponseException(AirbnbResponseException.Kind.INVALID_PAYLOAD);
        }
        JsonNode echo = body.path("search_parameters");
        JsonNode info = body.path("search_information");
        if (!echo.isObject() || !echo.hasNonNull("check_in_date") || !echo.hasNonNull("check_out_date")
                || !echo.hasNonNull("currency") || !echo.hasNonNull("adults") && !info.hasNonNull("adults")) {
            throw new AirbnbResponseException(AirbnbResponseException.Kind.INVALID_PAYLOAD);
        }
        if (!sameDate(echo.path("check_in_date"), query.checkIn())
                || !sameDate(echo.path("check_out_date"), query.checkOut())
                || !sameCurrency(echo.path("currency"), query.currency())
                || !optionalDate(info, "check_in_date", query.checkIn())
                || !optionalDate(info, "check_out_date", query.checkOut())
                || !optionalAdults(echo, query.adults()) || !optionalAdults(info, query.adults())
                || !optionalString(echo, "engine", "airbnb")
                || !optionalString(echo, "q", location)
                || !optionalString(echo, "type_of_place", "entire_home")
                || !optionalString(echo, "property_types", "apartment")) {
            throw new AirbnbResponseException(AirbnbResponseException.Kind.SEARCH_MISMATCH);
        }
        // Документированные строки выдачи Airbnb могут не иметь отдельного поля type.
        // Тогда доверяем только одновременно подтверждённым фильтрам всей выдачи.
        boolean confirmedFilters = matches(echo.path("type_of_place"), "entire_home")
                && matches(echo.path("property_types"), "apartment");
        JsonNode properties = body.path("properties");
        JsonNode count = info.path("total_results");
        if (properties.isMissingNode() && count.isIntegralNumber() && count.canConvertToInt() && count.intValue() == 0) {
            return List.of();
        }
        if (!properties.isArray()) throw new AirbnbResponseException(AirbnbResponseException.Kind.INVALID_PAYLOAD);

        var byId = new LinkedHashMap<String, Offer>();
        for (JsonNode property : properties) {
            mapper.apartmentOffer(property, query, confirmedFilters).ifPresent(offer ->
                    byId.merge(offer.sourceId(), offer, (first, second) ->
                            first.stayTotal() == null && second.stayTotal() != null ? second : first));
        }
        return List.copyOf(byId.values());
    }

    /** Ссылку не открываем: проверяем только параметры периода/группы, если они в ней есть. */
    static boolean bookingMatches(JsonNode property, Query query) {
        if (!property.has("booking_link")) return true;
        var link = property.path("booking_link");
        if (!link.isString()) return false;
        try {
            var address = java.net.URI.create(link.stringValue());
            if (!"https".equalsIgnoreCase(address.getScheme())
                    || !("www.airbnb.com".equalsIgnoreCase(address.getHost())
                    || "airbnb.com".equalsIgnoreCase(address.getHost()))) return false;
            var params = address.getRawQuery();
            if (params == null) return true;
            for (String item : params.split("&")) {
                String[] pair = item.split("=", 2);
                String key = java.net.URLDecoder.decode(pair[0], java.nio.charset.StandardCharsets.UTF_8);
                if (!List.of("check_in", "check_out", "adults").contains(key)) continue;
                if (pair.length != 2) return false;
                String value = java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8);
                if (key.equals("adults")) {
                    if (!Integer.toString(query.adults()).equals(value)) return false;
                } else {
                    LocalDate date = LocalDate.parse(value, LOCAL_DATE);
                    if (!date.equals(key.equals("check_in") ? query.checkIn() : query.checkOut())) return false;
                }
            }
            return true;
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            return false;
        }
    }

    static boolean optionalDate(JsonNode node, String field, LocalDate expected) {
        return !node.has(field) || sameDate(node.path(field), expected);
    }

    static boolean optionalAdults(JsonNode node, int adults) {
        if (!node.has("adults")) return true;
        JsonNode value = node.path("adults");
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == adults
                || value.isString() && Integer.toString(adults).equals(value.stringValue().strip());
    }

    static boolean sameCurrency(JsonNode value, Currency expected) {
        return matches(value, expected.getCurrencyCode());
    }

    private static boolean optionalString(JsonNode node, String field, String expected) {
        return !node.has(field) || matches(node.path(field), expected);
    }

    private static boolean matches(JsonNode value, String expected) {
        return value.isString() && expected.equalsIgnoreCase(value.stringValue().strip());
    }

    private static boolean sameDate(JsonNode value, LocalDate expected) {
        if (!value.isString()) return false;
        try {
            return expected.equals(LocalDate.parse(value.stringValue(), LOCAL_DATE));
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    @FunctionalInterface
    interface ApartmentRequest {
        JsonNode get(List<String> path, Map<String, String> query);
    }
}
