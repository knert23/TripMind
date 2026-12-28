package ru.tripmind.integration.openmeteo;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import ru.tripmind.planning.place.PlaceDirectory;
import tools.jackson.databind.JsonNode;

/** Погодный прогноз не управляет выдачей рейсов/жилья или построением прогулки. */
public final class OpenMeteoForecast {
    private static final String VARIABLES =
            "temperature_2m_min,temperature_2m_max,precipitation_probability_max";
    private final PlaceDirectory directory;
    private final Query query;

    public OpenMeteoForecast(PlaceDirectory directory, Query query) {
        this.directory = Objects.requireNonNull(directory);
        this.query = Objects.requireNonNull(query);
    }

    @FunctionalInterface
    public interface Query {
        JsonNode forecast(Map<String, String> parameters) throws Unavailable;
    }

    public static final class Unavailable extends RuntimeException {
        public Unavailable() { super("Прогноз Open-Meteo сейчас недоступен."); }
    }

    public enum Availability { AVAILABLE, NO_COVERAGE, UNAVAILABLE }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WeatherDay(LocalDate date, BigDecimal minCelsius, BigDecimal maxCelsius,
                             Integer precipitationProbability) {}

    public record Forecast(List<WeatherDay> days, Availability availability) {
        public Forecast { days = List.copyOf(days); }
    }

    /** Обе границы включены: день выезда тоже может иметь доступный прогноз. */
    public Forecast find(String cityId, LocalDate from, LocalDate through) {
        var city = directory.find(cityId);
        if (city.isEmpty() || from == null || through == null || through.isBefore(from)) {
            return new Forecast(List.of(), Availability.NO_COVERAGE);
        }
        var location = city.get();
        var params = new LinkedHashMap<String, String>();
        params.put("latitude", location.center().get(1).toString());
        params.put("longitude", location.center().get(0).toString());
        params.put("timezone", location.timeZone());
        params.put("daily", VARIABLES);
        params.put("temperature_unit", "celsius");
        // Просим только текущий опубликованный горизонт, не подаём даты поездки как даты модели.
        params.put("forecast_days", "16");
        try {
            return intersect(query.forecast(Map.copyOf(params)), location.timeZone(), from, through);
        } catch (Unavailable error) {
            return new Forecast(List.of(), Availability.UNAVAILABLE);
        }
    }

    private static Forecast intersect(JsonNode result, String timeZone, LocalDate from, LocalDate through) {
        if (result == null || !result.isObject() || result.path("error").asBoolean(false)) return unavailable();
        var daily = result.path("daily");
        var dates = daily.path("time");
        if (!dates.isArray()) return unavailable();
        if (dates.isEmpty()) return new Forecast(List.of(), Availability.NO_COVERAGE);
        if (!sameTimeZone(timeZone, result.path("timezone"))) return unavailable();
        var minValues = daily.path("temperature_2m_min");
        var maxValues = daily.path("temperature_2m_max");
        var rainValues = daily.path("precipitation_probability_max");
        if (!minValues.isArray() || !maxValues.isArray()) return unavailable();

        var actual = new TreeMap<LocalDate, WeatherDay>();
        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = date(dates.path(i));
            if (date == null || date.isBefore(from) || date.isAfter(through)) continue;
            BigDecimal min = temperature(minValues.path(i));
            BigDecimal max = temperature(maxValues.path(i));
            if (min == null || max == null || min.compareTo(max) > 0) continue;
            JsonNode rain = rainValues.path(i);
            Integer percent = null;
            if (rain.isIntegralNumber() && rain.canConvertToInt()) {
                int amount = rain.intValue();
                if (amount >= 0 && amount <= 100) percent = amount;
            }
            actual.putIfAbsent(date, new WeatherDay(date, min, max, percent));
        }
        return new Forecast(List.copyOf(actual.values()),
                actual.isEmpty() ? Availability.NO_COVERAGE : Availability.AVAILABLE);
    }

    private static boolean sameTimeZone(String expected, JsonNode value) {
        if (!value.isString()) return false;
        try { return ZoneId.of(expected).getRules().equals(ZoneId.of(value.stringValue()).getRules()); }
        catch (DateTimeException ignored) { return false; }
    }

    private static BigDecimal temperature(JsonNode value) {
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) return null;
        return value.decimalValue();
    }

    private static LocalDate date(JsonNode node) {
        if (!node.isString()) return null;
        try { return LocalDate.parse(node.stringValue()); }
        catch (DateTimeException ignored) { return null; }
    }

    private static Forecast unavailable() { return new Forecast(List.of(), Availability.UNAVAILABLE); }
}
